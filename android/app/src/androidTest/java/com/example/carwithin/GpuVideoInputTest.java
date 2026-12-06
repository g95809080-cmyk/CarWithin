package com.example.carwithin;

import android.graphics.Color;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.SystemClock;

import androidx.test.ext.junit.runners.AndroidJUnit4;

import org.junit.Test;
import org.junit.runner.RunWith;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

@RunWith(AndroidJUnit4.class)
public class GpuVideoInputTest {
    @Test
    public void encodesVideoFromTheExternalTexture() throws Exception {
        int width = 800;
        int height = 352;
        MediaFormat format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        format.setInteger(MediaFormat.KEY_BIT_RATE, 2_500_000);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, 25);
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        MediaCodec codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            try (var gpu = new GpuEncoderSurface(codec.createInputSurface(), width, height, true)) {
                codec.start();
                var input = gpu.decoderSurface();
                assertNotNull(input);
                var canvas = input.lockCanvas(null);
                try {
                    canvas.drawColor(Color.GREEN);
                } finally {
                    input.unlockCanvasAndPost(canvas);
                }
                long deadline = SystemClock.elapsedRealtime() + 3_000;
                while (!gpu.hasFreshVideo() && SystemClock.elapsedRealtime() < deadline) {
                    SystemClock.sleep(10);
                }
                assertTrue("SurfaceTexture must receive the posted frame", gpu.hasFreshVideo());
                long sourceSize = ((long) width << 32) | height;
                var viewport = StreamProfile.Viewport.full(width, height);
                for (int frame = 0; frame < 2; frame++) {
                    assertTrue(gpu.submitVideo(frame * 40_000L, sourceSize, StreamProfile.Scale.FIT, viewport));
                }
                boolean encoded = false;
                var info = new MediaCodec.BufferInfo();
                deadline = SystemClock.elapsedRealtime() + 5_000;
                while (!encoded && SystemClock.elapsedRealtime() < deadline) {
                    int index = codec.dequeueOutputBuffer(info, 10_000);
                    if (index < 0) continue;
                    encoded = info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0;
                    codec.releaseOutputBuffer(index, false);
                }
                assertTrue("Encoder must emit a video frame", encoded);
                codec.stop();
            }
        } finally {
            codec.release();
        }
    }
}
