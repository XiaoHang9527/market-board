package cn.marketboard.tv;

/** Selects frames on an absolute timeline and leaves retained presentation times intact. */
final class VideoFrameSelection {
    private static final int MAX_FRAME_RATE = 30;
    private static final long MICROS_PER_SECOND = 1_000_000L;

    final int frameRate;
    private static final long LEGACY_INTERVAL_US = 33_000L;

    private final long slotOffset;
    private final boolean compatibilityMode;
    private long startUs = -1;
    private long lastSlot = -1;
    private long lastKeptUs = -1;

    VideoFrameSelection(int declaredFrameRate) {
        this(declaredFrameRate, false);
    }

    static VideoFrameSelection compatibility() {
        return new VideoFrameSelection(0, true);
    }

    private VideoFrameSelection(int declaredFrameRate, boolean compatibilityMode) {
        this.compatibilityMode = compatibilityMode;
        frameRate = chooseRate(declaredFrameRate);
        // A high-rate source may have several frames in each output interval.
        // Do not start an interval early enough to pick the previous source frame at its nominal rate.
        long jitterAllowance = MICROS_PER_SECOND / 4;
        slotOffset = declaredFrameRate >= 48
                ? Math.min(jitterAllowance, MICROS_PER_SECOND * frameRate / (2L * declaredFrameRate))
                : jitterAllowance;
    }

    private static int chooseRate(int declaredFrameRate) {
        // Use an even divisor for high-rate sources, for example 50 to 25 or 60 to 30.
        // Use the normal ceiling for low and unknown rates so metadata does not discard near-30 fps input.
        if (declaredFrameRate >= 48) {
            int step = (declaredFrameRate - 1) / MAX_FRAME_RATE + 1;
            if (declaredFrameRate % step == 0) return declaredFrameRate / step;
        }
        return MAX_FRAME_RATE;
    }

    boolean hasSelectedFrame() {
        return lastKeptUs >= 0;
    }

    boolean keep(long timestampUs) {
        if (timestampUs < 0) return false;
        if (compatibilityMode) {
            if (lastKeptUs >= 0 && timestampUs - lastKeptUs < LEGACY_INTERVAL_US) return false;
            lastKeptUs = timestampUs;
            return true;
        }
        // Adjacent slots can meet at a boundary. Keep very close timestamps out of the muxer.
        if (lastKeptUs >= 0 && timestampUs - lastKeptUs < MICROS_PER_SECOND / (2L * frameRate)) return false;
        if (startUs < 0) startUs = timestampUs;
        if (timestampUs < startUs) return false;
        long elapsedUs = timestampUs - startUs;
        // A frame may land a quarter of an interval early. The absolute grid still bounds the rate.
        long slot = (elapsedUs / MICROS_PER_SECOND) * frameRate
                + (elapsedUs % MICROS_PER_SECOND * frameRate + slotOffset) / MICROS_PER_SECOND;
        if (slot <= lastSlot) return false;
        lastSlot = slot;
        lastKeptUs = timestampUs;
        return true;
    }
}
