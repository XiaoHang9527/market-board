package cn.marketboard.tv;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.SystemClock;

import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.util.MediaFormatUtil;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.decoder.DecoderInputBuffer;
import androidx.media3.exoplayer.FormatHolder;
import androidx.media3.exoplayer.source.SampleQueue;
import androidx.media3.exoplayer.upstream.Allocation;
import androidx.media3.exoplayer.upstream.Allocator;
import androidx.media3.exoplayer.upstream.DefaultAllocator;
import androidx.media3.extractor.DefaultExtractorInput;
import androidx.media3.extractor.DummyTrackOutput;
import androidx.media3.extractor.Extractor;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.PositionHolder;
import androidx.media3.extractor.SeekMap;
import androidx.media3.extractor.TrackOutput;
import androidx.media3.extractor.mp4.Mp4Extractor;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;

/** Reads MP4/MOV tracks the system extractor cannot recognize. */
@OptIn(markerClass = UnstableApi.class)
final class Mp4TrackSource implements Closeable, ExtractorOutput {
    private static final int MAX_SAMPLE_QUEUE_BYTES = 16 * 1024 * 1024;
    static final int VIDEO = C.TRACK_TYPE_VIDEO;
    static final int AUDIO = C.TRACK_TYPE_AUDIO;
    private final RandomAccessFile file;
    private final Mp4Extractor extractor = new Mp4Extractor();
    private final PositionHolder seek = new PositionHolder();
    private final SampleQueue samples = SampleQueue.createWithoutDrm(new BoundedAllocator());
    private final FormatHolder holder = new FormatHolder();
    private final DecoderInputBuffer sample =
            new DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_DISABLED);
    private final long fileSize;
    private final int trackType;
    private final VideoStore.Active active;
    private DefaultExtractorInput input;
    private SeekMap timeline;
    private int matchingTracks;
    private boolean ended;

    Mp4TrackSource(File source, int trackType, VideoStore.Active active) throws IOException {
        this.trackType = trackType;
        this.active = active;
        fileSize = source.length();
        file = new RandomAccessFile(source, "r");
        try {
            input = new DefaultExtractorInput(file::read, 0, fileSize);
            if (!extractor.sniff(input)) throw new IOException("Unrecognized MP4 or MOV container");
            input.resetPeekPosition();
            extractor.init(this);
            long readDeadline = SystemClock.elapsedRealtime() + LegacyVideoTranscoder.STALL_TIMEOUT_MS;
            while (timeline == null && !ended) step(readDeadline);
            Format format = samples.getUpstreamFormat();
            if (trackType == VIDEO && (matchingTracks != 1 || format == null
                    || format.width <= 0 || format.height <= 0 || durationUs() <= 0)) {
                throw new IOException("No usable MP4 video track");
            }
            if ((matchingTracks > 0 && format == null) || (format != null && format.drmInitData != null)) {
                throw new IOException("MP4 track format is unavailable or protected");
            }
        } catch (IOException | RuntimeException failure) {
            try {
                close();
            } catch (IOException cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
            }
            throw failure;
        }
    }

    MediaFormat format() {
        return MediaFormatUtil.createMediaFormatFromFormat(samples.getUpstreamFormat());
    }

    long durationUs() {
        return timeline == null ? C.TIME_UNSET : timeline.getDurationUs();
    }

    boolean hasTrack() {
        return samples.getUpstreamFormat() != null;
    }

    long queueSample(MediaCodec decoder, int index) throws IOException {
        sample.data = decoder.getInputBuffer(index);
        sample.clear();
        long readDeadline = SystemClock.elapsedRealtime() + LegacyVideoTranscoder.STALL_TIMEOUT_MS;
        while (true) {
            int result = samples.read(holder, sample, 0, ended);
            if (result == C.RESULT_BUFFER_READ) {
                if (sample.isEndOfStream()) {
                    decoder.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                    return -1;
                }
                if (sample.isEncrypted() || sample.hasSupplementalData()) {
                    throw new IOException("Unsupported protected or supplemental MP4 sample");
                }
                long timestamp = Math.max(0, sample.timeUs);
                decoder.queueInputBuffer(index, 0, sample.data.position(), timestamp, 0);
                samples.discardToRead();
                return timestamp;
            }
            if (result == C.RESULT_NOTHING_READ) step(readDeadline);
        }
    }

    private void step(long readDeadline) throws IOException {
        LegacyVideoTranscoder.checkActive(active);
        if (SystemClock.elapsedRealtime() >= readDeadline) throw new IOException("MP4 read timed out");
        int result = extractor.read(input, seek);
        if (result == Extractor.RESULT_SEEK) {
            if (seek.position < 0 || seek.position > fileSize) throw new IOException("Invalid MP4 seek");
            file.seek(seek.position);
            input = new DefaultExtractorInput(file::read, seek.position, fileSize);
        } else {
            ended = result == Extractor.RESULT_END_OF_INPUT;
        }
    }

    @Override public TrackOutput track(int id, int type) {
        if (type == trackType && ++matchingTracks == 1) return samples;
        return new DummyTrackOutput();
    }

    @Override public void endTracks() { }

    @Override public void seekMap(SeekMap value) {
        timeline = value;
    }

    private static final class BoundedAllocator implements Allocator {
        private final DefaultAllocator delegate = new DefaultAllocator(true, 64 * 1024);

        @Override public Allocation allocate() {
            if (delegate.getTotalBytesAllocated() >= MAX_SAMPLE_QUEUE_BYTES) {
                throw new IllegalArgumentException("MP4 sample exceeds the video queue limit");
            }
            return delegate.allocate();
        }

        @Override public void release(Allocation allocation) { delegate.release(allocation); }
        @Override public void release(AllocationNode node) { delegate.release(node); }
        @Override public void trim() { delegate.trim(); }
        @Override public int getTotalBytesAllocated() { return delegate.getTotalBytesAllocated(); }
        @Override public int getIndividualAllocationLength() { return delegate.getIndividualAllocationLength(); }
    }

    @Override public void close() throws IOException {
        try {
            samples.release();
            extractor.release();
        } finally {
            file.close();
        }
    }
}
