package hev.htproxy;

/**
 * JNI binding for hev-socks5-tunnel 2.21.0.
 *
 * <p>hev's src/hev-jni.c registers its natives against this exact package and
 * class name in JNI_OnLoad (PKGNAME=hev/htproxy, CLSNAME=TProxyService). Keep
 * the class name and method signatures aligned with the pinned HEV build in
 * scripts/build-hev.sh. The library itself is built from upstream
 * heiher/hev-socks5-tunnel (MIT) and copied into jniLibs as
 * libhev-socks5-tunnel.so.
 */
public final class TProxyService {
    private TProxyService() {
    }

    static {
        System.loadLibrary("hev-socks5-tunnel");
    }

    /** Starts HEV on a borrowed TUN fd; the caller keeps ownership of the fd. */
    public static native boolean TProxyStartService(String config_path, int fd);

    /** Stops HEV and joins its worker thread. */
    public static native boolean TProxyStopService();

    public static native boolean TProxyIsRunning();

    /** Returns {txPackets, txBytes, rxPackets, rxBytes}. */
    public static native long[] TProxyGetStats();
}
