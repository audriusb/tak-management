# Third-party software

The code in this repository is MIT-licensed (see [LICENSE](LICENSE)). Release
builds also contain the following third-party components, each under its own
license:

| Component | Where | License |
|---|---|---|
| [Tailscale](https://github.com/tailscale/tailscale) client library (`tsnet`) and its Go dependencies | native tunnel library in the ATAK and TAKX plugins | BSD-3-Clause (dependencies: BSD/MIT/Apache-2.0) |
| [JNA](https://github.com/java-native-access/jna) | bundled in the TAKX plugin jar (`lib/jna-*.jar`) | used under Apache-2.0 (JNA is dual-licensed Apache-2.0 / LGPL-2.1); license text inside the bundled jar |

Not distributed by this project: TAK Server, ATAK, TAKX (obtain them from
tak.gov / the TAK Product Center under their terms) and the container images
the deployment kit pulls (Keycloak, FreeIPA, Headscale, Headplane, MediaMTX,
MapProxy, PostgreSQL, nginx — each under its own license).
