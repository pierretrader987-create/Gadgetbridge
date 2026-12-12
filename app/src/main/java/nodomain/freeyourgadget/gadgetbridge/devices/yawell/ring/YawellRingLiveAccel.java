package nodomain.freeyourgadget.gadgetbridge.devices.yawell.ring;

/**
 * ColmiAccel v6: bridge between the ring's raw sensor stream and the live X/Y/Z screen.
 * The screen registers a listener; the device support turns the stream on and feeds the samples.
 */
public final class YawellRingLiveAccel {
    public interface Listener {
        /** Raw 12 bit values of the three axes (about 512 per g, not calibrated) */
        void onSample(int x, int y, int z);
    }

    public interface Controller {
        void setStreaming(boolean on);
    }

    private static volatile Listener listener;
    private static volatile Controller controller;

    private YawellRingLiveAccel() {
    }

    public static Listener getListener() {
        return listener;
    }

    public static void setController(final Controller c) {
        controller = c;
    }

    public static void clearController(final Controller c) {
        if (controller == c) controller = null;
    }

    public static void setListener(final Listener l) {
        listener = l;
        final Controller c = controller;
        if (c != null) c.setStreaming(l != null);
    }
}
