package diagnostic;

public final class WorkerCounters {
    static {
        System.load(System.getProperty("counter.lib"));
    }
    public static native void begin();
    private static native long[] end();
    private static native void busyOnCpu6();
    public static void finish(long operations, long nanos, boolean measured) {
        long[] c = end();
        if (measured) {
            System.out.printf("WORKER tid=%d cpu=%d ops=%d ns=%d cycles=%d instructions=%d enabled=%d running=%d%n",
                    c[0],c[1],operations,nanos,c[2],c[3],c[4],c[5]);
        }
    }
}
