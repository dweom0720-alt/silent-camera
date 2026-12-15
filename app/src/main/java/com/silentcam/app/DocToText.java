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

    /** 글자 인식 결과 한 줄 (페이지 전체 좌표) */
    private static final class Ln {
        String text; float l, t, r, b;
        float h() { return b - t; }
        float cy() { return (t + b) / 2f; }
    }

    private static final int TARGET_W = 1800;   // 글자가 충분히 크게 보이도록 맞추는 가로 폭
    private static final int STRIP_H = 900;     // 한 번에 인식할 띠 높이
    private static final int OVERLAP = 160;     // 띠끼리 겹치는 부분(줄이 잘리지 않게)

    /**
     * 한글 인식 정확도 높이기:
     * 1) 가로 1800px로 맞춤(작은 글자는 키움)  2) 그림자 지우고 바탕 하얗게
     * 3) 위에서 아래로 띠를 잘라 하나씩 인식(통째로 넣으면 인식기가 줄여서 작은 글자가 뭉개짐)
     * 4) 줄 위치로 다시 읽는 순서대로 정렬
     */
    private static String recognize(Bitmap src) throws Exception {
        float sc = TARGET_W / (float) src.getWidth();
        int w = TARGET_W, h = Math.max(1, Math.round(src.getHeight() * sc));
        Bitmap b = Bitmap.createScaledBitmap(src, w, h, true);
        int[] px = new int[w * h];
        b.getPixels(px, 0, w, 0, 0, w, h);
        if (b != src) b.recycle();
        int[] g = Core.toGray(px);
        long sum = 0;
        for (int v : g) sum += v;
        if (sum / g.length > 110) Core.flattenGray(g, w, h); // 밝은 종이·화면만 보정 (다크모드 화면은 그대로)
        for (int i = 0; i < px.length; i++) px[i] = 0xFF000000 | (g[i] * 0x010101);
        Bitmap gray = Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888);

        java.util.List<Ln> lines = new java.util.ArrayList<>();
        int step = STRIP_H - OVERLAP;
        for (int y0 = 0; y0 < h; y0 += step) {
            int sh = Math.min(STRIP_H, h - y0);
            if (sh < 40 && y0 > 0) break;
            Bitmap strip = Bitmap.createBitmap(gray, 0, y0, w, sh);
            Text t = Tasks.await(ocr().process(InputImage.fromBitmap(strip, 0)));
            strip.recycle();
            for (Text.TextBlock blk : t.getTextBlocks()) {
                for (Text.Line line : blk.getLines()) {
                    android.graphics.Rect r = line.getBoundingBox();
                    if (r == null || line.getText().trim().isEmpty()) continue;
                    Ln ln = new Ln();
                    ln.text = line.getText().trim();
                    ln.l = r.left; ln.r = r.right; ln.t = r.top + y0; ln.b = r.bottom + y0;
                    // 띠 끝에 걸려 잘린 줄은 버림(다음 띠에서 온전히 읽힘)
                    boolean cutBottom = r.bottom >= sh - 4 && y0 + sh < h;
                    boolean cutTop = r.top <= 4 && y0 > 0;
                    if (cutBottom || cutTop) continue;
                    addDedup(lines, ln);
                }
            }
            if (y0 + sh >= h) break;
        }
        gray.recycle();
        return layout(lines);
    }

    /** 겹치는 부분에서 두 번 읽힌 줄은 하나만 남김 */
    private static void addDedup(java.util.List<Ln> lines, Ln n) {
        for (int i = 0; i < lines.size(); i++) {
            Ln o = lines.get(i);
            float ix = Math.min(o.r, n.r) - Math.max(o.l, n.l);
            float iy = Math.min(o.b, n.b) - Math.max(o.t, n.t);
            if (ix <= 0 || iy <= 0) continue;
            float inter = ix * iy;
            float small = Math.min((o.r - o.l) * o.h(), (n.r - n.l) * n.h());
            if (small > 0 && inter / small > 0.5f) {
                if (n.text.length() > o.text.length()) lines.set(i, n);
                return;
            }
        }
        lines.add(n);
    }

    /** 줄들을 위→아래, 같은 높이는 왼→오른 순서로 이어 붙임. 간격이 넓으면 문단 나눔 */
    private static String layout(java.util.List<Ln> lines) {
        if (lines.isEmpty()) return "";
        lines.sort((a, c) -> Float.compare(a.cy(), c.cy()));
        java.util.List<java.util.List<Ln>> rows = new java.util.ArrayList<>();
        for (Ln ln : lines) {
            java.util.List<Ln> last = rows.isEmpty() ? null : rows.get(rows.size() - 1);
            if (last != null) {
                Ln ref = last.get(0);
                if (Math.abs(ln.cy() - ref.cy()) < Math.min(ln.h(), ref.h()) * 0.6f) { last.add(ln); continue; }
            }
            java.util.List<Ln> row = new java.util.ArrayList<>();
            row.add(ln);
            rows.add(row);
        }
        StringBuilder sb = new StringBuilder();
        float prevBottom = -1, prevH = 0;
        for (java.util.List<Ln> row : rows) {
            row.sort((a, c) -> Float.compare(a.l, c.l));
            float top = Float.MAX_VALUE, bottom = 0, hh = 0;
            StringBuilder line = new StringBuilder();
            float prevR = -1;
            for (Ln ln : row) {
                // 같은 줄에서 멀리 떨어진 글은 표의 다른 칸 → " | "로 구분
                if (line.length() > 0) line.append(ln.l - prevR > ln.h() * 1.5f ? " | " : " ");
                line.append(ln.text);
                prevR = ln.r;
                top = Math.min(top, ln.t);
                bottom = Math.max(bottom, ln.b);
                hh = Math.max(hh, ln.h());
            }
            if (sb.length() > 0) {
                boolean para = prevBottom >= 0 && top - prevBottom > Math.max(hh, prevH) * 0.9f;
                sb.append(para ? "\n\n" : "\n");
            }
            sb.append(line);
            prevBottom = bottom;
            prevH = hh;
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
