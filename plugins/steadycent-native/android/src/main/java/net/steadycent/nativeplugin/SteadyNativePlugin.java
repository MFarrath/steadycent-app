package net.steadycent.nativeplugin;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.graphics.Rect;
import android.net.Uri;
import android.util.Base64;

import androidx.activity.result.ActivityResult;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.IntentSenderRequest;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.exifinterface.media.ExifInterface;

import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.documentscanner.GmsDocumentScanner;
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions;
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning;
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult;
import com.google.mlkit.vision.text.Text;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.TextRecognizer;
import com.google.mlkit.vision.text.latin.TextRecognizerOptions;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * SteadyCent's own Android features, called from the app as Capacitor.Plugins.SteadyNative
 * (same methods and results as the iPhone version):
 *  - scanDocument(): Google's document scanner (finds the receipt's edges, straightens and cleans it up).
 *    Resolves { pages: [base64 JPEG] }, rejects with code "cancelled" if the person backs out.
 *  - recognizeText({ image: base64 }): Google's on-device text recognition (ML Kit). Nothing leaves the phone.
 *    Resolves { text } with one printed line per row, left to right, so a name and its price stay together.
 *  - isAvailable(): { scanner, text }
 */
@CapacitorPlugin(name = "SteadyNative")
public class SteadyNativePlugin extends Plugin {
    private static final int MAX_PIXELS = 6_000_000;
    private final ExecutorService work = Executors.newSingleThreadExecutor();
    private ActivityResultLauncher<IntentSenderRequest> scanLauncher;
    private PluginCall scanCall;
    private TextRecognizer recognizer;

    @Override
    public void load() {
        // Must be registered while the app is starting up.
        scanLauncher = getActivity().registerForActivityResult(
                new ActivityResultContracts.StartIntentSenderForResult(), this::onScanResult);
    }

    @PluginMethod
    public void isAvailable(PluginCall call) {
        JSObject r = new JSObject();
        r.put("scanner", scanLauncher != null);
        r.put("text", true);
        call.resolve(r);
    }

    // ---- document scanner ----

    @PluginMethod
    public void scanDocument(PluginCall call) {
        if (scanLauncher == null) { call.reject("The document scanner isn't available on this device.", "unavailable"); return; }
        GmsDocumentScannerOptions options = new GmsDocumentScannerOptions.Builder()
                .setGalleryImportAllowed(true)
                .setPageLimit(6)
                .setResultFormats(GmsDocumentScannerOptions.RESULT_FORMAT_JPEG)
                .setScannerMode(GmsDocumentScannerOptions.SCANNER_MODE_FULL)
                .build();
        GmsDocumentScanner scanner = GmsDocumentScanning.getClient(options);
        scanner.getStartScanIntent(getActivity())
                .addOnSuccessListener(sender -> {
                    scanCall = call;
                    scanLauncher.launch(new IntentSenderRequest.Builder(sender).build());
                })
                .addOnFailureListener(e -> call.reject("The document scanner isn't available on this device.", "unavailable"));
    }

    private void onScanResult(ActivityResult result) {
        PluginCall call = scanCall;
        scanCall = null;
        if (call == null) return;
        if (result.getResultCode() != Activity.RESULT_OK || result.getData() == null) {
            call.reject("Cancelled", "cancelled");
            return;
        }
        GmsDocumentScanningResult scan = GmsDocumentScanningResult.fromActivityResultIntent(result.getData());
        if (scan == null || scan.getPages() == null || scan.getPages().isEmpty()) {
            call.reject("No pages were scanned.", "failed");
            return;
        }
        List<Uri> uris = new ArrayList<>();
        for (GmsDocumentScanningResult.Page p : scan.getPages()) uris.add(p.getImageUri());
        work.execute(() -> {
            JSArray pages = new JSArray();
            for (Uri uri : uris) {
                try (InputStream in = getContext().getContentResolver().openInputStream(uri)) {
                    if (in == null) continue;
                    byte[] bytes = readAll(in);
                    Bitmap bmp = decode(bytes);
                    if (bmp == null) continue;
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    bmp.compress(Bitmap.CompressFormat.JPEG, 85, out);
                    pages.put(Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP));
                } catch (Exception ignored) { }
            }
            if (pages.length() == 0) { call.reject("No pages were scanned.", "failed"); return; }
            JSObject r = new JSObject();
            r.put("pages", pages);
            call.resolve(r);
        });
    }

    // ---- text recognition ----

    @PluginMethod
    public void recognizeText(PluginCall call) {
        String b64 = call.getString("image");
        if (b64 == null) { call.reject("That image couldn't be read.", "bad_image"); return; }
        work.execute(() -> {
            Bitmap bmp;
            try { bmp = decode(Base64.decode(b64, Base64.DEFAULT)); } catch (Exception e) { bmp = null; }
            if (bmp == null) { call.reject("That image couldn't be read.", "bad_image"); return; }
            if (recognizer == null) recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS);
            recognizer.process(InputImage.fromBitmap(bmp, 0))
                    .addOnSuccessListener(text -> {
                        JSObject r = new JSObject();
                        r.put("text", rows(text));
                        call.resolve(r);
                    })
                    .addOnFailureListener(e -> call.reject("Text recognition failed.", "failed"));
        });
    }

    /** Groups recognised lines that sit on the same printed row (a name and its price), top to bottom. */
    private static String rows(Text text) {
        class Piece { String s; int left; float mid; int h; }
        List<Piece> pieces = new ArrayList<>();
        for (Text.TextBlock b : text.getTextBlocks()) {
            for (Text.Line l : b.getLines()) {
                Rect box = l.getBoundingBox();
                if (box == null) continue;
                Piece p = new Piece();
                p.s = l.getText(); p.left = box.left; p.mid = box.exactCenterY(); p.h = Math.max(1, box.height());
                pieces.add(p);
            }
        }
        pieces.sort((a, b) -> Float.compare(a.mid, b.mid));
        List<List<Piece>> rows = new ArrayList<>();
        for (Piece p : pieces) {
            List<Piece> last = rows.isEmpty() ? null : rows.get(rows.size() - 1);
            if (last != null && Math.abs(last.get(0).mid - p.mid) < Math.max(last.get(0).h, p.h) * 0.55f) last.add(p);
            else { List<Piece> row = new ArrayList<>(); row.add(p); rows.add(row); }
        }
        StringBuilder sb = new StringBuilder();
        for (List<Piece> row : rows) {
            row.sort((a, b) -> Integer.compare(a.left, b.left));
            StringBuilder line = new StringBuilder();
            for (Piece p : row) { if (line.length() > 0) line.append("  "); line.append(p.s); }
            if (sb.length() > 0) sb.append('\n');
            sb.append(line);
        }
        return sb.toString();
    }

    // ---- helpers ----

    /** Decodes an image, turns it upright from its EXIF data and shrinks it to at most about 6 megapixels. */
    private static Bitmap decode(byte[] bytes) throws Exception {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(bytes, 0, bytes.length, bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inSampleSize = 1;
        // Halve while the result would still be at least the target size; the exact shrink happens below.
        while ((long) (bounds.outWidth / (opts.inSampleSize * 2)) * (bounds.outHeight / (opts.inSampleSize * 2)) >= MAX_PIXELS) {
            opts.inSampleSize *= 2;
        }
        Bitmap bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.length, opts);
        if (bmp == null) return null;
        int rotation = 0;
        try { rotation = new ExifInterface(new ByteArrayInputStream(bytes)).getRotationDegrees(); } catch (Exception ignored) { }
        long px = (long) bmp.getWidth() * bmp.getHeight();
        float scale = px > MAX_PIXELS ? (float) Math.sqrt((double) MAX_PIXELS / px) : 1f;
        if (rotation != 0 || scale < 1f) {
            Matrix m = new Matrix();
            if (scale < 1f) m.postScale(scale, scale);
            if (rotation != 0) m.postRotate(rotation);
            Bitmap turned = Bitmap.createBitmap(bmp, 0, 0, bmp.getWidth(), bmp.getHeight(), m, true);
            if (turned != bmp) bmp.recycle();
            bmp = turned;
        }
        return bmp;
    }

    private static byte[] readAll(InputStream in) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[65536];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        return out.toByteArray();
    }
}
