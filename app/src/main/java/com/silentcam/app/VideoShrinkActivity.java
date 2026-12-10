package com.silentcam.app;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Bundle;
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
import androidx.media3.common.Effect;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.effect.Presentation;
import androidx.media3.transformer.Composition;
import androidx.media3.transformer.DefaultEncoderFactory;
import androidx.media3.transformer.EditedMediaItem;
import androidx.media3.transformer.Effects;
import androidx.media3.transformer.ExportException;
import androidx.media3.transformer.ExportResult;
import androidx.media3.transformer.ProgressHolder;
import androidx.media3.transformer.Transformer;
import androidx.media3.transformer.VideoEncoderSettings;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 동영상 용량 줄이기. 폰의 하드웨어 인코더로 해상도·비트레이트를 낮춰 다시 저장(원본은 그대로).
 * 갤러리에서 동영상을 공유해도 열림.
 */
public class VideoShrinkActivity extends AppCompatActivity {

    public static final String EXTRA_URI = "uri";
    private static final int PICK = 8;

    private static final String[] NAMES = {"고화질", "보통", "저용량"};
    private static final String[] DESC = {
            "1080p · 큰 화면에서도 선명 (원본 4K 대비 약 1/8)",
            "720p · 카톡·메일 보내기 좋음 (약 1/20)",
            "480p · 용량 최소, 휴대폰으로 보기용 (약 1/50)"};
    private static final int[] SHORT_SIDE = {1080, 720, 480};
    private static final int[] BITRATE = {6_000_000, 2_500_000, 1_000_000};

    private float dp;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();

    private static final class Row {
        Uri uri; String name; long size;
        TextView status;
        Uri out;
        boolean done;
    }

    private final List<Row> rows = new ArrayList<>();
    private LinearLayout list;
    private TextView emptyText, startBtn, shareBtn, levelDesc, summary;
    private TextView[] levelChips;
    private CheckBox delBox;
    private int level = 1;
    private boolean running = false;
    private Transformer transformer;
    private long sumBefore, sumAfter;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        dp = getResources().getDisplayMetrics().density;
        level = getSharedPreferences("cam", MODE_PRIVATE).getInt("vidLevel", 1);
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
        if (transformer != null) transformer.cancel();
        io.shutdown();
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
        TextView title = text("동영상 용량 줄이기", 18, Color.WHITE);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        head.addView(back, new LinearLayout.LayoutParams(px(48), px(48)));
        head.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        root.addView(head);

        TextView pick = text("＋ 동영상 고르기 (여러 개 가능)", 15, Color.WHITE);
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
        emptyText = text("줄일 동영상을 고르세요.\n갤러리에서 동영상 선택 → 공유 → '동영상 용량 줄이기' 로 보내도 됩니다.",
                14, 0xFF9A9AA0);
        emptyText.setGravity(Gravity.CENTER);
        emptyText.setPadding(px(24), px(40), px(24), px(40));
        box.addView(emptyText);
        sv.addView(box);
        root.addView(sv, new LinearLayout.LayoutParams(-1, 0, 1));

        LinearLayout bottom = new LinearLayout(this);
        bottom.setOrientation(LinearLayout.VERTICAL);
        bottom.setBackgroundColor(0xFF1C1C20);
        bottom.setPadding(px(12), px(10), px(12), px(14));
        bottom.addView(text("압축 정도", 13, 0xFFB0B0B8));
        LinearLayout lr = new LinearLayout(this);
        lr.setPadding(0, px(6), 0, 0);
        levelChips = new TextView[NAMES.length];
        for (int i = 0; i < NAMES.length; i++) {
            TextView t = text(NAMES[i], 13, Color.WHITE);
            t.setGravity(Gravity.CENTER);
            t.setPadding(0, px(8), 0, px(8));
            final int l = i;
            t.setOnClickListener(v -> { if (!running) setLevel(l); });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1);
            lp.rightMargin = px(4);
            lr.addView(t, lp);
            levelChips[i] = t;
        }
        bottom.addView(lr);
        levelDesc = text("", 12, 0xFFB0B0B8);
        levelDesc.setPadding(px(2), px(6), 0, 0);
        bottom.addView(levelDesc);
        delBox = new CheckBox(this);
        delBox.setText("줄인 뒤 원본 삭제 (이 앱으로 찍은 영상만)");
        delBox.setTextColor(Color.WHITE);
        delBox.setTextSize(13);
        bottom.addView(delBox);
        summary = text("", 13, 0xFFFFD54F);
        summary.setPadding(px(2), px(4), 0, 0);
        summary.setVisibility(View.GONE);
        bottom.addView(summary);

        LinearLayout btns = new LinearLayout(this);
        startBtn = text("", 16, Color.WHITE);
        startBtn.setGravity(Gravity.CENTER);
        startBtn.setTypeface(Typeface.DEFAULT_BOLD);
        startBtn.setOnClickListener(v -> start());
        shareBtn = text("모두 공유", 15, Color.WHITE);
        shareBtn.setGravity(Gravity.CENTER);
        round(shareBtn, 0xFF3A3A40, 14);
        shareBtn.setVisibility(View.GONE);
        shareBtn.setOnClickListener(v -> shareAll());
        btns.addView(startBtn, new LinearLayout.LayoutParams(0, px(52), 2));
        LinearLayout.LayoutParams sl = new LinearLayout.LayoutParams(0, px(52), 1);
        sl.leftMargin = px(8);
        btns.addView(shareBtn, sl);
        LinearLayout.LayoutParams bl = new LinearLayout.LayoutParams(-1, -2);
        bl.topMargin = px(8);
        bottom.addView(btns, bl);
        root.addView(bottom);

        setLevel(level);
        refresh();
        return root;
    }

    private void setLevel(int l) {
        level = l;
        getSharedPreferences("cam", MODE_PRIVATE).edit().putInt("vidLevel", l).apply();
        for (int i = 0; i < levelChips.length; i++) {
            round(levelChips[i], i == l ? 0xFFFFD54F : 0xFF2A2A2E, 18);
            levelChips[i].setTextColor(i == l ? Color.BLACK : Color.WHITE);
            levelChips[i].setTypeface(i == l ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        }
        levelDesc.setText(DESC[l]);
    }

    // ───────── 파일 받기 ─────────

    private void pickFiles() {
        if (running) return;
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("video/*");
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
        if (Intent.ACTION_SEND.equals(a)) {
            Uri u = i.getParcelableExtra(Intent.EXTRA_STREAM);
            if (u != null) got.add(u);
        } else if (Intent.ACTION_SEND_MULTIPLE.equals(a)) {
            ArrayList<Uri> us = i.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (us != null) got.addAll(us);
        } else if (i.getStringExtra(EXTRA_URI) != null) {
            got.add(Uri.parse(i.getStringExtra(EXTRA_URI)));
        }
        addAll(got);
    }

    private void addAll(List<Uri> got) {
        if (got.isEmpty()) return;
        boolean hadDone = false;
        for (Row r : rows) if (r.done) { hadDone = true; break; }
        if (hadDone) { rows.clear(); list.removeAllViews(); }
        for (Uri u : got) {
            boolean dup = false;
            for (Row r : rows) if (r.uri.equals(u)) { dup = true; break; }
            if (dup) continue;
            Row r = new Row();
            r.uri = u;
            r.name = PdfShrink.displayName(getContentResolver(), u);
            r.size = PdfShrink.size(getContentResolver(), u);
            rows.add(r);
            addRowView(r);
        }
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
        TextView name = text(r.name, 14, Color.WHITE);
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
        r.status.setOnClickListener(v -> openOut(r));
        row.addView(col, new LinearLayout.LayoutParams(0, -2, 1));
        row.addView(x, new LinearLayout.LayoutParams(px(40), px(40)));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.bottomMargin = px(6);
        list.addView(row, lp);
    }

    private void refresh() {
        int waiting = 0, ok = 0;
        for (Row r : rows) { if (!r.done) waiting++; if (r.out != null) ok++; }
        emptyText.setVisibility(rows.isEmpty() ? View.VISIBLE : View.GONE);
        if (running) startBtn.setText("줄이는 중… (화면을 켜 두세요)");
        else if (waiting == 0) startBtn.setText(rows.isEmpty() ? "동영상을 먼저 고르세요" : "완료");
        else startBtn.setText("줄이기 시작 (" + waiting + "개)");
        boolean can = !running && waiting > 0;
        round(startBtn, can ? 0xFF2F6BFF : 0xFF3A3A40, 14);
        startBtn.setTextColor(can ? Color.WHITE : 0xFF9A9AA0);
        startBtn.setTextSize(running ? 13 : 16);
        shareBtn.setVisibility(!running && ok > 0 ? View.VISIBLE : View.GONE);
    }

    // ───────── 줄이기 (한 개씩 차례로) ─────────

    private void start() {
        if (running) return;
        boolean any = false;
        for (Row r : rows) if (!r.done) { any = true; break; }
        if (!any) return;
        running = true;
        sumBefore = 0;
        sumAfter = 0;
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        refresh();
        next();
    }

    private void next() {
        Row r = null;
        for (Row x : rows) if (!x.done) { r = x; break; }
        if (r == null) { finishAll(); return; }
        final Row row = r;
        row.status.setText("원본 " + fmt(row.size) + " · 준비 중…");
        File out;
        try {
            out = File.createTempFile("vid", ".mp4", getCacheDir());
        } catch (Exception e) {
            fail(row, "임시 파일을 만들 수 없습니다");
            return;
        }

        List<Effect> effects = new ArrayList<>();
        int outH = targetHeight(row.uri, SHORT_SIDE[level]);
        if (outH > 0) effects.add(Presentation.createForHeight(outH));
        EditedMediaItem item = new EditedMediaItem.Builder(MediaItem.fromUri(row.uri))
                .setEffects(new Effects(new ArrayList<AudioProcessor>(), effects))
                .build();

        transformer = new Transformer.Builder(this)
                .setVideoMimeType(MimeTypes.VIDEO_H264)
                .setEncoderFactory(new DefaultEncoderFactory.Builder(this)
                        .setRequestedVideoEncoderSettings(
                                new VideoEncoderSettings.Builder().setBitrate(BITRATE[level]).build())
                        .setEnableFallback(true)
                        .build())
                .addListener(new Transformer.Listener() {
                    @Override
                    public void onCompleted(Composition c, ExportResult res) {
                        ui.removeCallbacksAndMessages(null);
                        saveResult(row, out);
                    }

                    @Override
                    public void onError(Composition c, ExportResult res, ExportException e) {
                        ui.removeCallbacksAndMessages(null);
                        //noinspection ResultOfMethodCallIgnored
                        out.delete();
                        fail(row, "변환 실패 (" + e.getErrorCodeName() + ")");
                    }
                })
                .build();
        transformer.start(item, out.getAbsolutePath());
        pollProgress(row);
    }

    private void pollProgress(Row row) {
        ui.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (transformer == null || row.done) return;
                ProgressHolder h = new ProgressHolder();
                if (transformer.getProgress(h) == Transformer.PROGRESS_STATE_AVAILABLE) {
                    row.status.setText("원본 " + fmt(row.size) + " · " + h.progress + "% 처리 중");
                }
                ui.postDelayed(this, 500);
            }
        }, 500);
    }

    /** 화면에 보이는 방향 기준으로, 짧은 변이 target이 되게 하는 높이 (이미 작으면 0 = 크기 유지) */
    private int targetHeight(Uri u, int target) {
        MediaMetadataRetriever m = new MediaMetadataRetriever();
        try {
            m.setDataSource(this, u);
            int w = Integer.parseInt(m.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH));
            int h = Integer.parseInt(m.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT));
            String rs = m.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
            int rot = rs == null ? 0 : Integer.parseInt(rs);
            if (rot == 90 || rot == 270) { int t = w; w = h; h = t; }
            int shortSide = Math.min(w, h);
            if (shortSide <= target) return 0;
            int outH = Math.round(h * (target / (float) shortSide));
            return outH - (outH % 2);
        } catch (Exception e) {
            return 0;
        } finally {
            try { m.release(); } catch (Exception ignored) { }
        }
    }

    private void saveResult(Row row, File out) {
        row.status.setText("원본 " + fmt(row.size) + " · 저장 중…");
        final boolean del = delBox.isChecked();
        io.execute(() -> {
            long after = out.length();
            String msg;
            int color;
            Uri saved = null;
            try {
                if (row.size > 0 && after >= row.size) {
                    msg = fmt(row.size) + " · 이미 작아서 그대로 둠 (더 낮은 압축 정도로 다시 해보세요)";
                    color = 0xFFB0B0B8;
                    sumBefore += row.size;
                    sumAfter += row.size;
                } else {
                    saved = save(out, row.name);
                    int pct = row.size > 0 ? (int) Math.round(100.0 * (row.size - after) / row.size) : 0;
                    String delMsg = "";
                    if (del) delMsg = deleteOriginal(row.uri) ? " · 원본 삭제함" : " · 원본은 삭제 못 함";
                    msg = fmt(row.size) + " → " + fmt(after) + " (" + pct + "% 감소)" + delMsg + " · 눌러서 보기";
                    color = 0xFF7CD992;
                    sumBefore += row.size;
                    sumAfter += after;
                }
            } catch (Exception e) {
                msg = "실패: " + (e.getMessage() == null ? "저장할 수 없습니다" : e.getMessage());
                color = 0xFFFF7A7A;
            } finally {
                //noinspection ResultOfMethodCallIgnored
                out.delete();
            }
            final String m = msg;
            final int c = color;
            final Uri s = saved;
            ui.post(() -> {
                row.done = true;
                row.out = s;
                row.status.setText(m);
                row.status.setTextColor(c);
                next();
            });
        });
    }

    private void fail(Row row, String msg) {
        row.done = true;
        row.status.setText("실패: " + msg);
        row.status.setTextColor(0xFFFF7A7A);
        next();
    }

    private void finishAll() {
        running = false;
        transformer = null;
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        summary.setText("합계 " + fmt(sumBefore) + " → " + fmt(sumAfter) + " · 저장 위치: DCIM > Camera (파일명 끝 '_압축')");
        summary.setVisibility(View.VISIBLE);
        refresh();
    }

    private Uri save(File f, String name) throws Exception {
        String base = name;
        int dot = base.lastIndexOf('.');
        if (dot > 0) base = base.substring(0, dot);
        ContentResolver cr = getContentResolver();
        ContentValues cv = new ContentValues();
        cv.put(MediaStore.Video.Media.DISPLAY_NAME, base + "_압축.mp4");
        cv.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
        cv.put(MediaStore.Video.Media.RELATIVE_PATH, "DCIM/Camera");
        cv.put(MediaStore.Video.Media.IS_PENDING, 1);
        Uri uri = cr.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv);
        if (uri == null) throw new Exception("저장 공간에 파일을 만들 수 없습니다");
        try (InputStream in = new FileInputStream(f); OutputStream os = cr.openOutputStream(uri)) {
            if (os == null) throw new Exception("파일을 열 수 없습니다");
            byte[] buf = new byte[1 << 16];
            int k;
            while ((k = in.read(buf)) > 0) os.write(buf, 0, k);
        } catch (Exception e) {
            cr.delete(uri, null, null);
            throw e;
        }
        ContentValues done = new ContentValues();
        done.put(MediaStore.Video.Media.IS_PENDING, 0);
        cr.update(uri, done, null, null);
        return uri;
    }

    /** 이 앱이 찍은 영상만 지울 수 있음(다른 앱 영상은 권한이 없어 실패) */
    private boolean deleteOriginal(Uri u) {
        try {
            if (!MediaStore.AUTHORITY.equals(u.getAuthority())) {
                // 파일 선택기로 고른 경우 원래 위치를 찾아 지우기 시도
                if (android.provider.DocumentsContract.isDocumentUri(this, u))
                    return android.provider.DocumentsContract.deleteDocument(getContentResolver(), u);
                return false;
            }
            return getContentResolver().delete(u, null, null) > 0;
        } catch (Exception e) {
            return false;
        }
    }

    private void openOut(Row r) {
        if (r.out == null) return;
        try {
            Intent o = new Intent(Intent.ACTION_VIEW);
            o.setDataAndType(r.out, "video/mp4");
            o.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(o);
        } catch (Exception ignored) { }
    }

    private void shareAll() {
        ArrayList<Uri> outs = new ArrayList<>();
        for (Row r : rows) if (r.out != null) outs.add(r.out);
        if (outs.isEmpty()) return;
        Intent s;
        if (outs.size() == 1) {
            s = new Intent(Intent.ACTION_SEND);
            s.putExtra(Intent.EXTRA_STREAM, outs.get(0));
        } else {
            s = new Intent(Intent.ACTION_SEND_MULTIPLE);
            s.putParcelableArrayListExtra(Intent.EXTRA_STREAM, outs);
        }
        s.setType("video/mp4");
        s.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivity(Intent.createChooser(s, "줄인 동영상 보내기"));
    }

    private static String fmt(long b) {
        if (b < 0) return "?";
        if (b < 1024 * 1024) return String.format(Locale.US, "%.0fKB", b / 1024.0);
        if (b < 1024L * 1024 * 1024) return String.format(Locale.US, "%.1fMB", b / 1024.0 / 1024.0);
        return String.format(Locale.US, "%.2fGB", b / 1024.0 / 1024.0 / 1024.0);
    }
}
