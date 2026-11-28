package cn.marketboard.tv;

import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.os.SystemClock;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Converts a non-AAC soundtrack to an AAC-only MP4 before the video is muxed. */
final class VideoAudioTranscoder {
    static final String AAC = "audio/mp4a-latm";

    interface Feed {
        boolean queue(MediaCodec decoder, int index) throws IOException;
    }

    static long convert(MediaFormat input, File output, VideoStore.Active active, Feed feed)
            throws IOException {
        MediaCodec decoder = MediaCodec.createDecoderByType(input.getString(MediaFormat.KEY_MIME));
        try {
            decoder.configure(input, null, null, 0);
            decoder.start();
            MediaMuxer muxer = new MediaMuxer(output.getPath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            try {
                return encode(feed, decoder, muxer, active);
            } finally {
                muxer.release();
            }
        } finally {
            LegacyVideoTranscoder.releaseCodec(decoder);
        }
    }

    private static long encode(Feed feed, MediaCodec decoder, MediaMuxer muxer,
                               VideoStore.Active active) throws IOException {
        MediaCodec.BufferInfo decoded = new MediaCodec.BufferInfo();
        MediaCodec.BufferInfo encoded = new MediaCodec.BufferInfo();
        MediaCodec encoder = null;
        PcmInput pcm = null;
        boolean sourceEnded = false;
        boolean decoderEnded = false;
        boolean encoderInputEnded = false;
        int track = -1;
        int pendingIndex = -1;
        long firstPcmUs = -1;
        long firstEncodedUs = Long.MIN_VALUE;
        long lastProgress = SystemClock.elapsedRealtime();

        try {
            while (true) {
                LegacyVideoTranscoder.checkActive(active);
                if (SystemClock.elapsedRealtime() - lastProgress > LegacyVideoTranscoder.STALL_TIMEOUT_MS) {
                    throw new IOException("Audio codec stopped making progress");
                }
                if (encoder != null) {
                    int index = encoder.dequeueOutputBuffer(encoded, 0);
                    if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        if (track >= 0) throw new IOException("AAC encoder changed format mid-stream");
                        track = muxer.addTrack(encoder.getOutputFormat());
                        muxer.start();
                    } else if (index >= 0) {
                        boolean ended = (encoded.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                        try {
                            if (encoded.size > 0 && (encoded.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                                if (track < 0) throw new IOException("Missing AAC output format");
                                if (firstEncodedUs == Long.MIN_VALUE) firstEncodedUs = encoded.presentationTimeUs;
                                encoded.presentationTimeUs -= firstEncodedUs;
                                muxer.writeSampleData(track, encoder.getOutputBuffer(index), encoded);
                            }
                        } finally {
                            encoder.releaseOutputBuffer(index, false);
                        }
                        if (ended) {
                            if (firstEncodedUs == Long.MIN_VALUE) throw new IOException("No AAC output was produced");
                            muxer.stop();
                            return firstPcmUs;
                        }
                        lastProgress = SystemClock.elapsedRealtime();
                    }
                }

                if (!sourceEnded) {
                    int index = decoder.dequeueInputBuffer(1_000);
                    if (index >= 0) {
                        sourceEnded = feed.queue(decoder, index);
                        lastProgress = SystemClock.elapsedRealtime();
                    }
                }
                if (!decoderEnded && pendingIndex < 0) {
                    int index = decoder.dequeueOutputBuffer(decoded, 1_000);
                    if (index >= 0) {
                        decoderEnded = (decoded.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                        if (decoded.size > 0 && (decoded.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                            MediaFormat format = decoder.getOutputFormat(index);
                            if (pcm == null) {
                                pcm = new PcmInput(format);
                                encoder = MediaCodec.createEncoderByType(AAC);
                                encoder.configure(pcm.encoderFormat(), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                                encoder.start();
                                firstPcmUs = Math.max(0, decoded.presentationTimeUs);
                            }
                            pcm.setBuffer(format, decoder.getOutputBuffer(index), decoded);
                            pendingIndex = index;
                        } else {
                            decoder.releaseOutputBuffer(index, false);
                        }
                        lastProgress = SystemClock.elapsedRealtime();
                    }
                }

                if (pendingIndex >= 0) {
                    int index = encoder.dequeueInputBuffer(1_000);
                    if (index >= 0) {
                        pcm.queue(encoder, index);
                        if (!pcm.hasFrames()) {
                            decoder.releaseOutputBuffer(pendingIndex, false);
                            pendingIndex = -1;
                        }
                        lastProgress = SystemClock.elapsedRealtime();
                    }
                } else if (decoderEnded && !encoderInputEnded) {
                    if (encoder == null) throw new IOException("Audio track did not produce PCM");
                    int index = encoder.dequeueInputBuffer(1_000);
                    if (index >= 0) {
                        encoder.queueInputBuffer(index, 0, 0, pcm.nextTimestamp(), MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        encoderInputEnded = true;
                    }
                } else if (encoderInputEnded) {
                    // Let the AAC encoder finish draining without busy-spinning.
                    SystemClock.sleep(5);
                }
            }
        } finally {
            LegacyVideoTranscoder.releaseCodec(encoder);
        }
    }

    private static final class PcmInput {
        private static final int PCM_SAMPLE_BYTES = 2;
        private final int rate;
        private final int channels;
        private final int outputChannels;
        private ByteBuffer data;
        private long timestamp;
        private int samplesRead;

        PcmInput(MediaFormat format) throws IOException {
            rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE);
            channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
            if (rate <= 0 || channels <= 0) throw new IOException("Invalid decoded audio layout");
            outputChannels = channels <= 2 ? channels : 1;
        }

        MediaFormat encoderFormat() {
            MediaFormat format = MediaFormat.createAudioFormat(AAC, rate, outputChannels);
            format.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            format.setInteger(MediaFormat.KEY_BIT_RATE, Math.min(rate * 4, outputChannels == 1 ? 96_000 : 128_000));
            return format;
        }

        void setBuffer(MediaFormat format, ByteBuffer buffer, MediaCodec.BufferInfo info) throws IOException {
            if (format.getInteger(MediaFormat.KEY_SAMPLE_RATE) != rate
                    || format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) != channels
                    || (format.containsKey(MediaFormat.KEY_PCM_ENCODING)
                            && format.getInteger(MediaFormat.KEY_PCM_ENCODING) != AudioFormat.ENCODING_PCM_16BIT)
                    || info.size % (channels * PCM_SAMPLE_BYTES) != 0) {
                throw new IOException("Unsupported decoded PCM layout");
            }
            buffer.position(info.offset);
            buffer.limit(info.offset + info.size);
            data = buffer.order(ByteOrder.nativeOrder());
            timestamp = Math.max(0, info.presentationTimeUs);
            samplesRead = 0;
        }

        boolean hasFrames() {
            return data.hasRemaining();
        }

        long nextTimestamp() {
            return timestamp + samplesRead * 1_000_000L / rate;
        }

        void queue(MediaCodec encoder, int index) throws IOException {
            ByteBuffer target = encoder.getInputBuffer(index).order(ByteOrder.nativeOrder());
            target.clear();
            int frames = Math.min(data.remaining() / (channels * PCM_SAMPLE_BYTES),
                    target.remaining() / (outputChannels * PCM_SAMPLE_BYTES));
            if (frames == 0) throw new IOException("AAC encoder input buffer cannot hold one PCM frame");
            if (channels == outputChannels) {
                int limit = data.limit();
                data.limit(data.position() + frames * channels * PCM_SAMPLE_BYTES);
                target.put(data);
                data.limit(limit);
            } else {
                // Older AAC encoders can accept mono or stereo. Preserve audio from all surround channels.
                for (int frame = 0; frame < frames; frame++) {
                    int mixed = 0;
                    for (int channel = 0; channel < channels; channel++) mixed += data.getShort();
                    target.putShort((short) (mixed / channels));
                }
            }
            encoder.queueInputBuffer(index, 0, target.position(), nextTimestamp(), 0);
            samplesRead += frames;
        }
    }
}
