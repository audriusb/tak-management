package com.takonboard.takx;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * android.util.Log look-alike on top of TAKX's slf4j, so code shared with
 * the Android plugin (OidcLogin, protocol classes) ports unchanged.
 * The tag is ignored: everything logs under "TakOnboard" (TAKX's takx.log).
 */
final class Log {
    private static final Logger L = LoggerFactory.getLogger("TakOnboard");

    private Log() {
    }

    static void v(String tag, String m) {
        L.trace(m);
    }

    static void d(String tag, String m) {
        L.debug(m);
    }

    static void i(String tag, String m) {
        L.info(m);
    }

    static void w(String tag, String m) {
        L.warn(m);
    }

    static void w(String tag, String m, Throwable t) {
        L.warn(m, t);
    }

    static void e(String tag, String m) {
        L.error(m);
    }

    static void e(String tag, String m, Throwable t) {
        L.error(m, t);
    }
}
