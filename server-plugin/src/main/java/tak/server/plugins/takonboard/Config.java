package tak.server.plugins.takonboard;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import tak.server.plugins.PluginConfiguration;

/**
 * Typed view of conf/plugins/tak.server.plugins.takonboard.TakOnboardPlugin.yaml.
 *
 * TAK parses the YAML for us (PluginConfiguration); nested sections come
 * back as Maps. The file holds secrets (Headscale API key, Keycloak client
 * secret): never log values from here.
 */
final class Config {

    /** Groups whose members may use the admin functions. */
    final List<String> adminGroups;

    final String headscaleUrl;
    final String headscaleApiKey;

    final String keycloakUrl;
    final String keycloakRealm;
    final String keycloakClientId;
    final String keycloakClientSecret;

    /** Only Keycloak groups with this prefix are offered or touched. */
    final String groupPrefix;

    final String takAdminUrl;
    final String takAdminP12;
    final String takAdminP12Password;

    /** Compromised-device records (see CompromiseStore). */
    final String stateFile;

    Config(PluginConfiguration c) {
        adminGroups = list(c, "adminGroups", List.of("tak_admins"));
        final Map<String, Object> hs = section(c, "headscale");
        headscaleUrl = str(hs, "url", "");
        headscaleApiKey = str(hs, "apiKey", "");
        final Map<String, Object> kc = section(c, "keycloak");
        keycloakUrl = str(kc, "url", "");
        keycloakRealm = str(kc, "realm", "master");
        keycloakClientId = str(kc, "clientId", "tak-onboard-admin");
        keycloakClientSecret = str(kc, "clientSecret", "");
        groupPrefix = str(kc, "groupPrefix", "tak_");
        final Map<String, Object> tak = section(c, "takAdmin");
        takAdminUrl = str(tak, "url", "https://127.0.0.1:8443");
        takAdminP12 = str(tak, "p12", "/opt/tak/certs/files/webadmin.p12");
        takAdminP12Password = str(tak, "p12Password", "atakatak");
        stateFile = c != null && c.containsProperty("stateFile")
                ? String.valueOf(c.getProperty("stateFile")).trim()
                : "/opt/tak/conf/plugins/takonboard-state.json";
    }

    /** What is configured, without values (for the startup log). */
    String summary() {
        return "adminGroups=" + adminGroups
                + " headscale=" + (headscaleApiKey.isEmpty() ? "off" : "on")
                + " keycloak=" + (keycloakClientSecret.isEmpty() ? "off" : "on")
                + " groupPrefix=" + groupPrefix;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> section(PluginConfiguration c,
            String key) {
        final Object o = c == null || !c.containsProperty(key) ? null
                : c.getProperty(key);
        return o instanceof Map ? (Map<String, Object>) o
                : Collections.emptyMap();
    }

    private static String str(Map<String, Object> m, String key, String def) {
        final Object o = m.get(key);
        return o == null ? def : o.toString().trim();
    }

    private static List<String> list(PluginConfiguration c, String key,
            List<String> def) {
        final Object o = c == null || !c.containsProperty(key) ? null
                : c.getProperty(key);
        if (!(o instanceof List))
            return def;
        final List<String> out = new ArrayList<>();
        for (Object x : (List<?>) o)
            out.add(String.valueOf(x).trim());
        return out;
    }
}
