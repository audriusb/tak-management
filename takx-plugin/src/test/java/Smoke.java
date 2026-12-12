// Smoke test: load the native library via JNA and call into it without a
// tailnet (probe must fail cleanly with "not started"-style error).
public class Smoke {
    public static void main(String[] a) throws Exception {
        java.io.File dir = new java.io.File(a[0]);
        java.lang.reflect.Method m = Class.forName("com.takonboard.takx.Tailnet")
                .getDeclaredMethod("api", java.io.File.class);
        m.setAccessible(true);
        m.invoke(null, dir);
        java.lang.reflect.Method p = Class.forName("com.takonboard.takx.Tailnet")
                .getDeclaredMethod("probe", String.class, int.class);
        p.setAccessible(true);
        try { p.invoke(null, "127.0.0.1:1", 500); System.out.println("probe ok?"); }
        catch (java.lang.reflect.InvocationTargetException e) { System.out.println("probe error (expected): " + e.getCause().getMessage()); }
        System.out.println("loaded from " + System.getProperties().get("takonboard.tailnet.api"));
    }
}
