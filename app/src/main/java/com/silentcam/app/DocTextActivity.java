package com.silentcam.app;

import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** PDF·사진 → AI용 텍스트(.md) 변환 화면. 공유로 보내도 열림 */
public class DocTextActivity extends AppCompatActivity {

    private static final int PICK = 9;
    /** 카메라 앱의 사진 고르기 화면에서 넘어온 사진 묶음 (한 문서로 합침) */
    public static final String EXTRA_PHOTOS = "photos";

    private float dp;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();

    private static final class Row {
        Uri uri; String name; String mime; long size;
        TextView status;
        Uri out; String md;
        boolean done;
        List<Uri> photos; // 사진 여러 장을 한 문서로
    }

    private final List<Row> rows = new ArrayList<>();
    private LinearLayout list;
    private TextView emptyText, startBtn, shareBtn, copyBtn, summary;
    private CheckBox ocrBox, pageBox;
    private boolean running = false;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        dp = getResources().getDisplayMetrics().density;
        setContentView(build());
        takeIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        takeIntent(i);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        worker.shutdownNow();
    }

    private int px(float v) { return Math.round(v * dp); }

    private TextView text(String s, int sp, int color) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        return t;
    }

    private void round(View v, int color, float r) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(px(r));
        v.setBackground(g);
    }

    private View build() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFF121214);

        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(px(4), px(4), px(8), px(4));
        TextView back = text("←", 22, Color.WHITE);
        back.setGravity(Gravity.CENTER);
        back.setOnClickListener(v -> finish());
        TextView title = text("AI용 텍스트 변환", 18, Color.WHITE);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        head.addView(back, new LinearLayout.LayoutParams(px(48), px(48)));
        head.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        root.addView(head);

        TextView info = text("PDF·사진을 글자만 남긴 마크다운(.md)으로 바꿈 → AI에 올릴 때 토큰이 크게 줄어듦", 12, 0xFF9A9AA0);
        info.setPadding(px(14), 0, px(14), px(6));
        root.addView(info);

        TextView pick = text("＋ PDF·사진 고르기 (여러 개 가능)", 15, Color.WHITE);
        pick.setGravity(Gravity.CENTER);
        round(pick, 0xFF2A2A2E, 14);
        pick.setOnClickListener(v -> pickFiles());
        LinearLayout.LayoutParams pl = new LinearLayout.LayoutParams(-1, px(50));
        pl.setMargins(px(12), px(4), px(12), px(8));
        root.addView(pick, pl);

        ScrollView sv = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(px(12), 0, px(12), px(8));
        box.addView(list);
        emptyText = text("변환할 PDF나 사진을 고르세요.\n'내 파일'·갤러리에서 선택 → 공유 → 'AI용 텍스트 변환' 으로 보내도 됩니다.",
                14, 0xFF9A9AA0);
        emptyText.setGravity(Gravity.CENTER);
        emptyText.setPadding(px(24), px(40), px(24), px(40));
        box.addView(emptyText);
        sv.addView(box);
        root.addView(sv, new LinearLayout.LayoutParams(-1, 0, 1));

        LinearLayout bottom = new LinearLayout(this);
        bottom.setOrientation(LinearLayout.VERTICAL);
        bottom.setBackgroundColor(0xFF1C1C20);
        bottom.setPadding(px(12), px(8), px(12), px(14));
        ocrBox = new CheckBox(this);
        ocrBox.setText("스캔한 쪽은 글자 인식(OCR)으로 읽기 (한글·영어)");
        ocrBox.setTextColor(Color.WHITE);
        ocrBox.setTextSize(13);
        ocrBox.setChecked(getSharedPreferences("cam", MODE_PRIVATE).getBoolean("mdOcr", true));
        ocrBox.setOnCheckedChangeListener((c, on) ->
                getSharedPreferences("cam", MODE_PRIVATE).edit().putBoolean("mdOcr", on).apply());
        bottom.addView(ocrBox);
        pageBox = new CheckBox(this);
        pageBox.setText("쪽 번호 표시 ([3쪽]) — AI가 쪽수를 짚어 답할 수 있음");
        pageBox.setTextColor(Color.WHITE);
        pageBox.setTextSize(13);
        pageBox.setChecked(getSharedPreferences("cam", MODE_PRIVATE).getBoolean("mdPage", true));
        pageBox.setOnCheckedChangeListener((c, on) ->
                getSharedPreferences("cam", MODE_PRIVATE).edit().putBoolean("mdPage", on).apply());
        bottom.addView(pageBox);
        summary = text("", 13, 0xFFFFD54F);
        summary.setPadding(px(2), px(4), 0, 0);
        summary.setVisibility(View.GONE);
        bottom.addView(summary);

        LinearLayout btns = new LinearLayout(this);
        startBtn = text("", 16, Color.WHITE);
        startBtn.setGravity(Gravity.CENTER);
        startBtn.setTypeface(Typeface.DEFAULT_BOLD);
        startBtn.setOnClickListener(v -> start());
        copyBtn = text("모두 복사", 14, Color.WHITE);
        copyBtn.setGravity(Gravity.CENTER);
        round(copyBtn, 0xFF3A3A40, 14);
        copyBtn.setVisibility(View.GONE);
        copyBtn.setOnClickListener(v -> copyAll());
        shareBtn = text("모두 공유", 14, Color.WHITE);
        shareBtn.setGravity(Gravity.CENTER);
        round(shareBtn, 0xFF3A3A40, 14);
        shareBtn.setVisibility(View.GONE);
        shareBtn.setOnClickListener(v -> shareAll());
        btns.addView(startBtn, new LinearLayout.LayoutParams(0, px(52), 2));
        LinearLayout.LayoutParams cl = new LinearLayout.LayoutParams(0, px(52), 1);
        cl.leftMargin = px(6);
        btns.addView(copyBtn, cl);
        LinearLayout.LayoutParams sl = new LinearLayout.LayoutParams(0, px(52), 1);
        sl.leftMargin = px(6);
        btns.addView(shareBtn, sl);
        LinearLayout.LayoutParams bl = new LinearLayout.LayoutParams(-1, -2);
        bl.topMargin = px(8);
        bottom.addView(btns, bl);
        root.addView(bottom);

        refresh();
        return root;
    }

    // ───────── 파일 받기 ─────────

    private void pickFiles() {
        if (running) return;
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"application/pdf", "image/*"});
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        startActivityForResult(i, PICK);
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != PICK || res != RESULT_OK || data == null) return;
        List<Uri> got = new ArrayList<>();
        if (data.getClipData() != null) {
            for (int k = 0; k < data.getClipData().getItemCount(); k++) got.add(data.getClipData().getItemAt(k).getUri());
        } else if (data.getData() != null) got.add(data.getData());
        addAll(got);
    }

    @SuppressWarnings("deprecation")
    private void takeIntent(Intent i) {
        if (i == null || running) return;
        List<Uri> got = new ArrayList<>();
        String a = i.getAction();
        ArrayList<Uri> ph = i.getParcelableArrayListExtra(EXTRA_PHOTOS);
        if (ph != null && !ph.isEmpty()) {
            addPhotoSet(ph);
            start(); // 고른 사진은 바로 변환 시작
            return;
        }
        if (Intent.ACTION_SEND.equals(a)) {
            Uri u = i.getParcelableExtra(Intent.EXTRA_STREAM);
            if (u != null) got.add(u);
        } else if (Intent.ACTION_SEND_MULTIPLE.equals(a)) {
            ArrayList<Uri> us = i.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (us != null) got.addAll(us);
        }
        addAll(got);
    }

    private void addAll(List<Uri> got) {
        if (got.isEmpty()) return;
        boolean hadDone = false;
        for (Row r : rows) if (r.done) { hadDone = true; break; }
        if (hadDone) { rows.clear(); list.removeAllViews(); }
        ContentResolver cr = getContentResolver();
        for (Uri u : got) {
            boolean dup = false;
            for (Row r : rows) if (r.uri.equals(u)) { dup = true; break; }
            if (dup) continue;
            Row r = new Row();
            r.uri = u;
            r.name = PdfShrink.displayName(cr, u);
            r.size = PdfShrink.size(cr, u);
            String m = cr.getType(u);
            if (m == null) m = r.name.toLowerCase(Locale.ROOT).endsWith(".pdf") ? "application/pdf" : "image/jpeg";
            r.mime = m;
            if (!m.startsWith("image/") && !m.equals("application/pdf")) continue;
            rows.add(r);
            addRowView(r);
        }
        summary.setVisibility(View.GONE);
        refresh();
    }

    private void addPhotoSet(List<Uri> ph) {
        boolean hadDone = false;
        for (Row r : rows) if (r.done) { hadDone = true; break; }
        if (hadDone) { rows.clear(); list.removeAllViews(); }
        Row r = new Row();
        r.photos = new ArrayList<>(ph);
        r.uri = ph.get(0);
        r.mime = "image/jpeg";
        r.name = "사진텍스트_" + new java.text.SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(new java.util.Date())
                + ".md";
        long sz = 0;
        for (Uri u : ph) sz += Math.max(0, PdfShrink.size(getContentResolver(), u));
        r.size = sz;
        rows.add(r);
        addRowView(r);
        summary.setVisibility(View.GONE);
        refresh();
    }

    private void addRowView(Row r) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(px(12), px(10), px(6), px(10));
        round(row, 0xFF1E1E22, 12);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        TextView name = text(r.photos != null ? "🖼 사진 " + r.photos.size() + "장 → 한 문서로 (고른 순서대로)"
                : (r.mime.startsWith("image/") ? "🖼 " : "📄 ") + r.name, 14, Color.WHITE);
        name.setSingleLine(true);
        name.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        r.status = text("원본 " + fmt(r.size) + " · 대기", 12, 0xFFB0B0B8);
        col.addView(name);
        col.addView(r.status);
        TextView x = text("✕", 16, 0xFF9A9AA0);
        x.setGravity(Gravity.CENTER);
        x.setOnClickListener(v -> {
            if (running) return;
            rows.remove(r);
            list.removeView(row);
            refresh();
        });
        row.setOnClickListener(v -> rowMenu(r));
        row.addView(col, new LinearLayout.LayoutParams(0, -2, 1));
        row.addView(x, new LinearLayout.LayoutParams(px(40), px(40)));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.bottomMargin = px(6);
        list.addView(row, lp);
    }

    private void refresh() {
        int waiting = 0, ok = 0;
        for (Row r : rows) { if (!r.done) waiting++; if (r.md != null) ok++; }
        emptyText.setVisibility(rows.isEmpty() ? View.VISIBLE : View.GONE);
        if (running) startBtn.setText("변환 중…");
        else if (waiting == 0) startBtn.setText(rows.isEmpty() ? "파일을 먼저 고르세요" : "완료");
        else startBtn.setText("텍스트로 변환 (" + waiting + "개)");
        boolean can = !running && waiting > 0;
        round(startBtn, can ? 0xFF2F6BFF : 0xFF3A3A40, 14);
        startBtn.setTextColor(can ? Color.WHITE : 0xFF9A9AA0);
        int vis = !running && ok > 0 ? View.VISIBLE : View.GONE;
        shareBtn.setVisibility(vis);
        copyBtn.setVisibility(vis);
    }

    // ───────── 변환 ─────────

    private void start() {
        if (running) return;
        List<Row> todo = new ArrayList<>();
        for (Row r : rows) if (!r.done) todo.add(r);
        if (todo.isEmpty()) return;
        running = true;
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        refresh();
        final boolean useOcr = ocrBox.isChecked(), marks = pageBox.isChecked();
        worker.execute(() -> {
            long sumIn = 0, sumOut = 0;
            for (Row r : todo) {
                ui.post(() -> r.status.setText("원본 " + fmt(r.size) + " · 읽는 중…"));
                try {
                    DocToText.Progress pg = (d, t) ->
                            ui.post(() -> r.status.setText("원본 " + fmt(r.size) + " · " + d + "/" + t + (r.photos != null ? "장" : "쪽")));
                    DocToText.Result res = r.photos != null
                            ? DocToText.convertPhotos(this, r.photos, DocToText.stripExt(r.name), marks, pg)
                            : DocToText.convert(this, r.uri, r.mime, useOcr, marks, pg);
                    byte[] bytes = res.markdown.getBytes(StandardCharsets.UTF_8);
                    Uri out = save(DocToText.stripExt(r.name) + ".md", bytes);
                    r.md = res.markdown;
                    r.out = out;
                    r.done = true;
                    sumIn += Math.max(0, r.size);
                    sumOut += bytes.length;
                    String ocrNote = res.ocrPages > 0 ? " · 글자인식 " + res.ocrPages + "쪽" : "";
                    String msg = fmt(r.size) + " → " + fmt(bytes.length) + " · " + res.markdown.length() + "자"
                            + ocrNote + " · 눌러서 복사·공유";
                    ui.post(() -> { r.status.setText(msg); r.status.setTextColor(0xFF7CD992); });
                } catch (Throwable e) {
                    r.done = true;
                    String m = e.getMessage() == null ? "변환할 수 없습니다" : e.getMessage();
                    ui.post(() -> { r.status.setText("실패: " + m); r.status.setTextColor(0xFFFF7A7A); });
                }
            }
            final long a = sumIn, b = sumOut;
            ui.post(() -> {
                running = false;
                getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                summary.setText("합계 " + fmt(a) + " → " + fmt(b) + " · 저장 위치: 다운로드 > 무음카메라 (.md)");
                summary.setVisibility(View.VISIBLE);
                refresh();
            });
        });
    }

    private Uri save(String name, byte[] data) throws Exception {
        ContentResolver cr = getContentResolver();
        ContentValues cv = new ContentValues();
        cv.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        cv.put(MediaStore.MediaColumns.MIME_TYPE, "text/markdown");
        cv.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/무음카메라");
        cv.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
        if (uri == null) throw new Exception("다운로드 폴더에 저장할 수 없습니다");
        try (OutputStream os = cr.openOutputStream(uri)) {
            if (os == null) throw new Exception("파일을 열 수 없습니다");
            os.write(data);
        } catch (Exception e) {
            cr.delete(uri, null, null);
            throw e;
        }
        ContentValues done = new ContentValues();
        done.put(MediaStore.MediaColumns.IS_PENDING, 0);
        cr.update(uri, done, null, null);
        return uri;
    }

    // ───────── 결과 쓰기 ─────────

    private void rowMenu(Row r) {
        if (r.md == null || running) return;
        String preview = r.md.length() > 600 ? r.md.substring(0, 600) + "\n…" : r.md;
        new AlertDialog.Builder(this)
                .setTitle(r.name)
                .setMessage(preview)
                .setPositiveButton("복사", (d, w) -> copy(r.md))
                .setNeutralButton("공유", (d, w) -> share(single(r.out)))
                .setNegativeButton("닫기", null)
                .show();
    }

    private ArrayList<Uri> single(Uri u) {
        ArrayList<Uri> l = new ArrayList<>();
        l.add(u);
        return l;
    }

    private void copyAll() {
        StringBuilder sb = new StringBuilder();
        for (Row r : rows) if (r.md != null) { if (sb.length() > 0) sb.append("\n\n"); sb.append(r.md); }
        copy(sb.toString());
    }

    private void copy(String s) {
        if (s.length() > 400_000) {
            new AlertDialog.Builder(this).setMessage("글이 너무 길어 복사할 수 없습니다. '공유'로 .md 파일을 보내 주세요.")
                    .setPositiveButton("확인", null).show();
            return;
        }
        ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        cm.setPrimaryClip(ClipData.newPlainText("문서 텍스트", s));
        android.widget.Toast.makeText(this, s.length() + "자 복사됨 → AI 채팅창에 붙여넣기", android.widget.Toast.LENGTH_SHORT).show();
    }

    private void shareAll() {
        ArrayList<Uri> outs = new ArrayList<>();
        for (Row r : rows) if (r.out != null) outs.add(r.out);
        share(outs);
    }

    private void share(ArrayList<Uri> outs) {
        if (outs.isEmpty() || outs.get(0) == null) return;
        Intent s;
        if (outs.size() == 1) {
            s = new Intent(Intent.ACTION_SEND);
            s.putExtra(Intent.EXTRA_STREAM, outs.get(0));
        } else {
            s = new Intent(Intent.ACTION_SEND_MULTIPLE);
            s.putParcelableArrayListExtra(Intent.EXTRA_STREAM, outs);
        }
        s.setType("text/markdown");
        s.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivity(Intent.createChooser(s, "텍스트 파일 보내기"));
    }

    private static String fmt(long b) {
        if (b < 0) return "?";
        if (b < 1024) return b + "B";
        if (b < 1024 * 1024) return String.format(Locale.US, "%.0fKB", b / 1024.0);
        return String.format(Locale.US, "%.1fMB", b / 1024.0 / 1024.0);
    }
}
