package com.silentcam.app;

import android.content.ContentResolver;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.pdf.PdfRenderer;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import com.google.android.gms.tasks.Tasks;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.Text;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.TextRecognizer;
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions;
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader;
import com.tom_roush.pdfbox.pdmodel.PDDocument;
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException;
import com.tom_roush.pdfbox.text.PDFTextStripper;

import java.io.IOException;
import java.io.InputStream;

/**
 * PDF·사진 → AI에 넣기 좋은 마크다운 텍스트 (MarkItDown과 같은 목적, 폰 안에서 처리).
 * - 글자가 들어 있는 PDF: 글자를 그대로 뽑음
 * - 스캔·사진처럼 글자가 그림인 쪽: 글자 인식(OCR, 한글·영어)으로 읽음
 */
public final class DocToText {
    private DocToText() { }

    public interface Progress { void on(int done, int total); }

    public static final class Result {
        public String markdown;
        public int pages, ocrPages;
    }

    private static boolean pdfboxReady = false;
    private static TextRecognizer ocr;

    private static synchronized TextRecognizer ocr() {
        if (ocr == null) ocr = TextRecognition.getClient(new KoreanTextRecognizerOptions.Builder().build());
        return ocr;
    }

    public static Result convert(Context ctx, Uri u, String mime, boolean useOcr, boolean pageMarks, Progress cb)
            throws Exception {
        String name = PdfShrink.displayName(ctx.getContentResolver(), u);
        if (mime != null && mime.startsWith("image/")) return image(ctx, u, name);
        return pdf(ctx, u, name, useOcr, pageMarks, cb);
    }

    /** 사진 여러 장 → 한 문서 (사진 1장 = 1쪽) */
    public static Result convertPhotos(Context ctx, java.util.List<Uri> photos, String title, boolean pageMarks,
                                       Progress cb) throws Exception {
        StringBuilder md = new StringBuilder("# ").append(title).append("\n");
        Result r = new Result();
        int n = photos.size();
        for (int i = 0; i < n; i++) {
            Bitmap b = PdfBuild.decode(ctx.getContentResolver(), photos.get(i), 2600);
            String t = "";
            if (b != null) { t = tidy(recognize(b)); b.recycle(); }
            if (pageMarks && n > 1) md.append("\n## [").append(i + 1).append("쪽]\n\n");
            else md.append("\n");
            md.append(t.isEmpty() ? "(글자 없음)" : t).append("\n");
            r.pages++;
            r.ocrPages++;
            if (cb != null) cb.on(i + 1, n);
        }
        r.markdown = md.toString();
        return r;
    }

    private static Result image(Context ctx, Uri u, String name) throws Exception {
        Bitmap b = PdfBuild.decode(ctx.getContentResolver(), u, 2600);
        if (b == null) throw new IOException("사진을 읽을 수 없습니다");
        String t = recognize(b);
        b.recycle();
        Result r = new Result();
        r.pages = 1;
        r.ocrPages = 1;
        r.markdown = "# " + stripExt(name) + "\n\n" + tidy(t) + "\n";
        return r;
    }

    private static Result pdf(Context ctx, Uri u, String name, boolean useOcr, boolean pageMarks, Progress cb)
            throws Exception {
        synchronized (DocToText.class) {
            if (!pdfboxReady) { PDFBoxResourceLoader.init(ctx.getApplicationContext()); pdfboxReady = true; }
        }
        ContentResolver cr = ctx.getContentResolver();
        StringBuilder md = new StringBuilder("# ").append(stripExt(name)).append("\n");
        Result r = new Result();
        PDDocument doc;
        try (InputStream in = cr.openInputStream(u)) {
            if (in == null) throw new IOException("파일을 열 수 없습니다");
            doc = PDDocument.load(in);
        } catch (InvalidPasswordException e) {
            throw new IOException("암호가 걸린 PDF는 변환할 수 없습니다");
        }
        ParcelFileDescriptor pfd = null;
        PdfRenderer renderer = null;
        try {
            int n = doc.getNumberOfPages();
            r.pages = n;
            PDFTextStripper st = new PDFTextStripper();
            st.setSortByPosition(true);
            for (int i = 1; i <= n; i++) {
                st.setStartPage(i);
                st.setEndPage(i);
                String t = st.getText(doc);
                if (useOcr && t.replaceAll("\\s", "").length() < 15) {
                    // 글자가 거의 없는 쪽 = 스캔 그림 → 글자 인식
                    if (renderer == null) {
                        pfd = cr.openFileDescriptor(u, "r");
                        if (pfd != null) renderer = new PdfRenderer(pfd);
                    }
                    if (renderer != null && i - 1 < renderer.getPageCount()) {
                        Bitmap bmp = render(renderer, i - 1);
                        String o = recognize(bmp);
                        bmp.recycle();
                        if (o.replaceAll("\\s", "").length() > 0) { t = o; r.ocrPages++; }
                    }
                }
                t = tidy(t);
                if (pageMarks && n > 1) md.append("\n## [").append(i).append("쪽]\n\n");
                else md.append("\n");
                md.append(t.isEmpty() ? "(내용 없음)" : t).append("\n");
                if (cb != null) cb.on(i, n);
            }
        } finally {
            doc.close();
            if (renderer != null) renderer.close();
            if (pfd != null) try { pfd.close(); } catch (Exception ignored) { }
        }
        r.markdown = md.toString();
        return r;
    }

    private static Bitmap render(PdfRenderer r, int i) {
        try (PdfRenderer.Page p = r.openPage(i)) {
            double scale = 2400.0 / Math.max(p.getWidth(), p.getHeight());
            int w = Math.max(1, (int) Math.round(p.getWidth() * scale));
            int h = Math.max(1, (int) Math.round(p.getHeight() * scale));
            Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            b.eraseColor(Color.WHITE);
            p.render(b, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT);
            return b;
        }
    }

    private static String recognize(Bitmap b) throws Exception {
        Text t = Tasks.await(ocr().process(InputImage.fromBitmap(b, 0)));
        StringBuilder sb = new StringBuilder();
        for (Text.TextBlock blk : t.getTextBlocks()) {
            if (sb.length() > 0) sb.append("\n\n");
            sb.append(blk.getText());
        }
        return sb.toString();
    }

    /** 줄 끝 공백·연속 빈 줄 정리 */
    static String tidy(String s) {
        if (s == null) return "";
        s = s.replace("\r\n", "\n").replace('\r', '\n').replace(' ', ' ');
        s = s.replaceAll("[ \\t]+\\n", "\n").replaceAll("\\n{3,}", "\n\n");
        return s.trim();
    }

    static String stripExt(String n) {
        int d = n.lastIndexOf('.');
        return d > 0 ? n.substring(0, d) : n;
    }
}
