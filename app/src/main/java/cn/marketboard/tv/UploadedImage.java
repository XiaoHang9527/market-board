package cn.marketboard.tv;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.media.ExifInterface;

import java.io.File;
import java.io.IOException;
import java.util.Locale;

/** Reads a still image at screen resolution without allocating a full camera-sized bitmap. */
final class UploadedImage {
    static final int MAX_MIB = 20;
    static final long MAX_BYTES = MAX_MIB * 1024L * 1024;
    static final long DISPLAY_MS = 8_000;
    private static final int LONG_EDGE = 1920;
    private static final int SHORT_EDGE = 1080;
    private static final long MAX_DECODE_PIXELS = 4_000_000;
    private static final String UNSUPPORTED = "电视无法读取这张图片。请使用 JPG、PNG 或 WebP 图片。";

    static boolean isImageName(String name) {
        return name != null && name.toLowerCase(Locale.ROOT).matches("(?s).*\\.(jpe?g|png|webp|heic|heif|avif|gif|bmp)");
    }

    static boolean isImage(BitmapFactory.Options bounds) {
        return bounds.outMimeType != null && bounds.outMimeType.startsWith("image/");
    }

    static BitmapFactory.Options bounds(File file) {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(file.getPath(), bounds);
        return bounds;
    }

    static Bitmap load(File file, BitmapFactory.Options bounds) throws IOException {
        String type = bounds.outMimeType;
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0
                || (!"image/jpeg".equals(type) && !"image/png".equals(type) && !"image/webp".equals(type))) {
            throw new VideoStore.Rejected(UNSUPPORTED);
        }
        BitmapFactory.Options decode = new BitmapFactory.Options();
        int sample = 1;
        while ((long) ceilDiv(bounds.outWidth, sample) * ceilDiv(bounds.outHeight, sample) > MAX_DECODE_PIXELS
                || Math.max(ceilDiv(bounds.outWidth, sample), ceilDiv(bounds.outHeight, sample)) > LONG_EDGE * 2) {
            sample *= 2;
        }
        decode.inSampleSize = sample;
        Bitmap original = BitmapFactory.decodeFile(file.getPath(), decode);
        if (original == null) throw new VideoStore.Rejected(UNSUPPORTED);
        Bitmap result = null;
        try {
            Matrix transform = "image/jpeg".equals(type) ? jpegOrientation(file) : new Matrix();
            int longEdge = Math.max(original.getWidth(), original.getHeight());
            int shortEdge = Math.min(original.getWidth(), original.getHeight());
            float scale = Math.min(1f, Math.min((float) LONG_EDGE / longEdge, (float) SHORT_EDGE / shortEdge));
            transform.postScale(scale, scale);
            result = transform.isIdentity() ? original
                    : Bitmap.createBitmap(original, 0, 0, original.getWidth(), original.getHeight(), transform, true);
            return result;
        } finally {
            if (result != original) original.recycle();
        }
    }

    private static int ceilDiv(int dimension, int sample) {
        return 1 + (dimension - 1) / sample;
    }

    private static Matrix jpegOrientation(File file) {
        Matrix matrix = new Matrix();
        int orientation;
        try {
            orientation = new ExifInterface(file.getPath())
                    .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
        } catch (IOException error) {
            return matrix;
        }
        switch (orientation) {
            case ExifInterface.ORIENTATION_FLIP_HORIZONTAL: matrix.setScale(-1, 1); break;
            case ExifInterface.ORIENTATION_ROTATE_180: matrix.setRotate(180); break;
            case ExifInterface.ORIENTATION_FLIP_VERTICAL: matrix.setScale(1, -1); break;
            case ExifInterface.ORIENTATION_TRANSPOSE: matrix.setRotate(90); matrix.postScale(-1, 1); break;
            case ExifInterface.ORIENTATION_ROTATE_90: matrix.setRotate(90); break;
            case ExifInterface.ORIENTATION_TRANSVERSE: matrix.setRotate(-90); matrix.postScale(-1, 1); break;
            case ExifInterface.ORIENTATION_ROTATE_270: matrix.setRotate(-90); break;
            default: break;
        }
        return matrix;
    }
}
