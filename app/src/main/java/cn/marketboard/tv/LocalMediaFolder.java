package cn.marketboard.tv;

import android.content.ContentResolver;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.CancellationSignal;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

final class LocalMediaFolder {
    private static final String[] COLUMNS = {
            Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS
    };

    static final class Entry {
        final Uri uri;
        final String name;
        final String id;
        final boolean image;

        Entry(Uri uri, String name, long size, long modified, boolean image) {
            this.uri = uri;
            this.name = name;
            String identity = ContentResolver.SCHEME_CONTENT.equals(uri.getScheme())
                    ? uri.getAuthority() + "/" + DocumentsContract.getDocumentId(uri) : uri.toString();
            this.id = importId(identity, name, size, modified);
            this.image = image;
        }
    }

    private LocalMediaFolder() {}

    static List<Entry> scan(ContentResolver resolver, Uri folder, CancellationSignal cancel) throws IOException {
        List<Entry> entries = new ArrayList<>();
        if (ContentResolver.SCHEME_FILE.equals(folder.getScheme())) {
            File directory = new File(folder.getPath());
            File[] files = directory.listFiles();
            if (files == null) throw new IOException("无法读取文件夹");
            for (File file : files) {
                cancel.throwIfCanceled();
                String name = file.getName();
                if (!file.isFile() || !isMedia(name, "")) continue;
                entries.add(new Entry(Uri.fromFile(file), name, file.length(), file.lastModified(),
                        UploadedImage.isImageName(name)));
            }
        } else if (ContentResolver.SCHEME_CONTENT.equals(folder.getScheme())) {
            Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(
                    folder, DocumentsContract.getTreeDocumentId(folder));
            try (Cursor rows = resolver.query(children, COLUMNS, null, null, null, cancel)) {
                if (rows == null) throw new IOException("无法读取文件夹");
                while (rows.moveToNext()) {
                    cancel.throwIfCanceled();
                    String id = rows.getString(0);
                    String name = rows.getString(1);
                    String mime = rows.getString(2);
                    boolean virtual = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N
                            && (rows.getInt(5) & Document.FLAG_VIRTUAL_DOCUMENT) != 0;
                    if (id == null || !isMedia(name, mime) || virtual) continue;
                    Uri document = DocumentsContract.buildDocumentUriUsingTree(folder, id);
                    entries.add(new Entry(document, name, rows.isNull(3) ? -1 : rows.getLong(3),
                            rows.getLong(4), isImage(name, mime)));
                }
            }
        } else {
            throw new IOException("无法读取文件夹");
        }
        Collections.sort(entries, (left, right) -> String.CASE_INSENSITIVE_ORDER.compare(left.name, right.name));
        return entries;
    }

    static boolean isMedia(String name, String mime) {
        if (name == null || name.isEmpty() || name.startsWith(".") || Document.MIME_TYPE_DIR.equals(mime)) {
            return false;
        }
        if (isImage(name, mime) || (mime != null && mime.startsWith("video/"))) return true;
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.endsWith(".mp4") || lower.endsWith(".mov") || lower.endsWith(".m4v")
                || lower.endsWith(".3gp") || lower.endsWith(".3g2") || lower.endsWith(".mkv")
                || lower.endsWith(".webm") || lower.endsWith(".avi") || lower.endsWith(".mpg")
                || lower.endsWith(".mpeg") || lower.endsWith(".ts") || lower.endsWith(".m2ts")
                || lower.endsWith(".mts") || lower.endsWith(".wmv") || lower.endsWith(".flv");
    }

    private static boolean isImage(String name, String mime) {
        return UploadedImage.isImageName(name) || "image/jpeg".equals(mime)
                || "image/png".equals(mime) || "image/webp".equals(mime);
    }

    private static String importId(String identity, String name, long size, long modified) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(("local-folder\n" + identity + "\n" + name + "\n" + size + "\n" + modified)
                    .getBytes(StandardCharsets.UTF_8));
            char[] hex = "0123456789abcdef".toCharArray();
            StringBuilder id = new StringBuilder(32);
            for (int i = 0; i < 16; i++) {
                id.append(hex[(hash[i] & 0xff) >>> 4]).append(hex[hash[i] & 0x0f]);
            }
            return id.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }
}
