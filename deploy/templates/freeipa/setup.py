# FreeIPA directory setup for the TAK stack — installed by tak-management/deploy.
#
# Runs INSIDE the FreeIPA container through FreeIPA's own tool:
#     ipa console /root/tak-stack-setup.py
# "ipa console" loads the API and logs in once; every call below then goes
# over the same session. (One "ipa <command>" per change would start a new
# Python process, load the whole API and log in again each time: 5-10 s each
# on a small server.)
#
# Input: /root/tak-stack-setup.json (written by the deploy step, 0600,
# deleted afterwards): names, DNs and passwords. Safe to run again: whatever
# exists already is left alone, whatever is missing is created.
#
# Everything lives inside main(): ipa console exec()s this file with separate
# global/local namespaces, so module-level imports would be invisible to the
# helper functions. Inside main() they are ordinary closure variables.


def main(api):
    import json
    import sys

    from ipalib import errors
    from ipapython.dn import DN

    cfg = json.load(open("/root/tak-stack-setup.json"))
    failures = []


    def call(command, *args, **kwargs):
        """Run one API command. "Already exists"/"nothing to change" are fine
        (reruns); member commands report per-member failures instead of
        raising, and "already a member" there is fine too."""
        try:
            result = api.Command[command](*args, **kwargs)
        except (errors.DuplicateEntry, errors.EmptyModlist):
            return None
        except Exception as e:  # anything else: report, carry on, fail at the end
            failures.append(f"{command} {' '.join(map(str, args))}: {e}")
            return None
        for kind, members in (result.get("failed") or {}).items():
            for mtype, items in (members or {}).items():
                for name, msg in items or []:
                    if "already a member" not in str(msg):
                        failures.append(f"{command} {args[0]}: {mtype} {name}: {msg}")
        return result


    def ensure_user(uid, first, last, password):
        """Create a user with a password that never expires. FreeIPA marks a
        password set by an admin as expired (change at first login); the users
        here never see FreeIPA, so the expiry is pushed out instead."""
        try:
            api.Command.user_show(uid)
            return
        except errors.NotFound:
            pass
        call("user_add", uid, givenname=first, sn=last, userpassword=password)
        call("user_mod", uid, setattr=["krbPasswordExpiration=20991231000000Z"])


    # Passwords set by admins or Keycloak must not expire: users never log in
    # to FreeIPA itself, so they could not renew them.
    call("pwpolicy_mod", krbmaxpwdlife=0)

    # Channels: the groups TAK Server and Keycloak work with.
    for group in cfg["groups"]:
        call("group_add", group, description="TAK channel")

    # Keycloak's LDAP account, with exactly the rights the user federation
    # needs: manage users (incl. passwords) and groups/membership.
    ensure_user(cfg["kc_user"], "Keycloak", "Service", cfg["kc_password"])
    # rerun: keep the account's password from expiring even if it already existed
    call("user_mod", cfg["kc_user"], setattr=["krbPasswordExpiration=20991231000000Z"])
    rights = ["read", "search", "compare", "write", "add", "delete"]
    call("permission_add", "TAK Stack - manage users",
         ipapermlocation=DN(cfg["users_dn"]), ipapermright=rights,
         attrs=["uid", "cn", "sn", "givenname", "displayname", "initials",
                "mail", "userpassword", "objectclass", "ipauniqueid"])
    call("permission_add", "TAK Stack - manage groups",
         ipapermlocation=DN(cfg["groups_dn"]), ipapermright=rights,
         attrs=["cn", "description", "member", "objectclass", "ipauniqueid"])
    call("privilege_add", "TAK Stack directory writer",
         description="Keycloak user federation")
    call("privilege_add_permission", "TAK Stack directory writer",
         permission=["TAK Stack - manage users", "TAK Stack - manage groups"])
    call("role_add", "TAK Stack Keycloak", description="Keycloak LDAP account")
    call("role_add_privilege", "TAK Stack Keycloak",
         privilege=["TAK Stack directory writer"])
    call("role_add_member", "TAK Stack Keycloak", user=[cfg["kc_user"]])

    # First admin: member of the admin channel (admin functions in TAK Onboard).
    ensure_user(cfg["admin_user"], cfg["admin_first"], cfg["admin_last"],
                cfg["admin_password"])
    call("group_add_member", cfg["admin_group"], user=[cfg["admin_user"]])

    if failures:
        for f in failures:
            print(f"FAILED: {f}")
        print(f"{len(failures)} FreeIPA change(s) failed")
        sys.exit(1)
    print("FreeIPA setup complete")


main(api)  # noqa: F821 (api is provided by ipa console)
