package com.silentcam.app;

import android.app.AlertDialog;
import android.content.ContentUris;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.LruCache;
import android.util.Size;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.CheckBox;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** 이 앱으로 찍은 사진을 골라 압축 PDF로 만드는 화면 */
public class PdfActivity extends AppCompatActivity {

    private static final int F_ALL = 0, F_PHOTO = 1, F_RANGE = 2;

    private float dp;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService thumbs = Executors.newFixedThreadPool(3);
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final ExecutorService est = Executors.newSingleThreadExecutor();
    private long[] perPage;        // 고른 사진으로 계산한 쪽당 크기(바이트), null이면 일반 문서 기준값
    private String estKey = "";    // 마지막으로 계산한 사진·보정 조합
    private int estGen = 0;
    private boolean estimating = false;
    private final LruCache<Long, Bitmap> cache = new LruCache<Long, Bitmap>(24 * 1024 * 1024) {
        @Override
        protected int sizeOf(Long k, Bitmap b) { return b.getByteCount(); }
    };

    private static final class Item { long id; Uri uri; boolean range; }

    private final List<Item> all = new ArrayList<>();
    private final List<Item> shown = new ArrayList<>();
    private final List<Long> picked = new ArrayList<>(); // 고른 순서 = PDF 쪽 순서

    private int filter = F_ALL;
    private int level = PdfBuild.NORMAL;
    private TextView[] filterChips, levelChips;
    private TextView makeBtn, selectAllBtn, levelDesc, emptyText;
    private TextView textBtn;
    private CheckBox cleanBox;
    private GridView grid;
    private Adapter adapter;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        dp = getResources().getDisplayMetrics().density;
        level = getSharedPreferences("cam", MODE_PRIVATE).getInt("pdfLevel", PdfBuild.NORMAL);
        setContentView(build());
        load();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        thumbs.shutdownNow();
        worker.shutdown();
        est.shutdownNow();
    }

    private int px(float v) { return Math.round(v * dp); }

    private TextView chip(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextColor(Color.WHITE);
        t.setTextSize(14);
        t.setGravity(Gravity.CENTER);
        t.setPadding(px(12), px(8), px(12), px(8));
        return t;
    }

    private void styleChip(TextView t, boolean on) {
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(px(18));
        g.setColor(on ? 0xFFFFD54F : 0xFF2A2A2E);
        t.setBackground(g);
        t.setTextColor(on ? Color.BLACK : Color.WHITE);
        t.setTypeface(on ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
    }

    private View build() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFF121214);

        // 머리줄
        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(px(4), px(4), px(8), px(4));
        TextView back = chip("←");
        back.setTextSize(22);
        back.setOnClickListener(v -> finish());
        TextView title = chip("PDF 만들기");
        title.setTextSize(18);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        selectAllBtn = chip("전체 선택");
        selectAllBtn.setOnClickListener(v -> toggleAll());
        head.addView(back, new LinearLayout.LayoutParams(px(48), px(48)));
        head.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        TextView shrinkBtn = chip("PDF 줄이기");
        GradientDrawable sg = new GradientDrawable();
        sg.setCornerRadius(px(16));
        sg.setColor(0xFF2F6BFF);
        shrinkBtn.setBackground(sg);
        shrinkBtn.setTextSize(13);
        shrinkBtn.setOnClickListener(v -> startActivity(new android.content.Intent(this, PdfShrinkActivity.class)));
        LinearLayout.LayoutParams shl = new LinearLayout.LayoutParams(-2, -2);
        shl.rightMargin = px(6);
        TextView mdBtn = chip("AI 텍스트");
        GradientDrawable mg = new GradientDrawable();
        mg.setCornerRadius(px(16));
        mg.setColor(0xFF7A4DFF);
        mdBtn.setBackground(mg);
        mdBtn.setTextSize(13);
        mdBtn.setOnClickListener(v -> startActivity(new android.content.Intent(this, DocTextActivity.class)));
        LinearLayout.LayoutParams mdl = new LinearLayout.LayoutParams(-2, -2);
        mdl.rightMargin = px(6);
        head.addView(mdBtn, mdl);
        head.addView(shrinkBtn, shl);
        head.addView(selectAllBtn);
        title.setGravity(Gravity.CENTER_VERTICAL | Gravity.LEFT);
        root.addView(head);

        // 사진 종류 고르기
        LinearLayout fr = new LinearLayout(this);
        fr.setPadding(px(10), 0, px(10), px(6));
        String[] fn = {"전체", "사진", "범위촬영"};
        filterChips = new TextView[fn.length];
        for (int i = 0; i < fn.length; i++) {
            TextView t = chip(fn[i]);
            final int f = i;
            t.setOnClickListener(v -> { filter = f; applyFilter(); });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
            lp.rightMargin = px(6);
            fr.addView(t, lp);
            filterChips[i] = t;
        }
        root.addView(fr);

        // 사진 목록
        FrameLayout gridBox = new FrameLayout(this);
        grid = new GridView(this);
        grid.setColumnWidth(px(108));
        grid.setNumColumns(GridView.AUTO_FIT);
        grid.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
        grid.setHorizontalSpacing(px(3));
        grid.setVerticalSpacing(px(3));
        grid.setPadding(px(3), 0, px(3), 0);
        adapter = new Adapter();
        grid.setAdapter(adapter);
        grid.setOnItemClickListener((p, v, pos, id) -> togglePick(shown.get(pos).id));
        gridBox.addView(grid, new FrameLayout.LayoutParams(-1, -1));
        emptyText = chip("이 앱으로 찍은 사진이 없습니다");
        emptyText.setTextColor(0xFF9A9AA0);
        emptyText.setVisibility(View.GONE);
        gridBox.addView(emptyText, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));
        root.addView(gridBox, new LinearLayout.LayoutParams(-1, 0, 1));

        // 아래쪽: 압축 정도 + 만들기
        LinearLayout bottom = new LinearLayout(this);
        bottom.setOrientation(LinearLayout.VERTICAL);
        bottom.setBackgroundColor(0xFF1C1C20);
        bottom.setPadding(px(12), px(10), px(12), px(14));
        TextView lt = chip("압축 정도");
        lt.setGravity(Gravity.LEFT);
        lt.setPadding(px(2), 0, 0, px(6));
        lt.setTextColor(0xFFB0B0B8);
        lt.setTextSize(13);
        bottom.addView(lt);
        LinearLayout lr = new LinearLayout(this);
        levelChips = new TextView[PdfBuild.NAMES.length];
        for (int i = 0; i < PdfBuild.NAMES.length; i++) {
            TextView t = chip(PdfBuild.NAMES[i]);
            t.setTextSize(13);
            t.setPadding(px(4), px(6), px(4), px(6));
            final int l = i;
            t.setOnClickListener(v -> setLevel(l));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1);
            lp.rightMargin = px(4);
            lr.addView(t, lp);
            levelChips[i] = t;
        }
        bottom.addView(lr);
        levelDesc = chip("");
        levelDesc.setGravity(Gravity.LEFT);
        levelDesc.setPadding(px(2), px(6), 0, 0);
        levelDesc.setTextColor(0xFFB0B0B8);
        levelDesc.setTextSize(12);
        bottom.addView(levelDesc);
        cleanBox = new CheckBox(this);
        cleanBox.setText("문서 보정 (그림자 지우고 바탕 하얗게)");
        cleanBox.setTextColor(Color.WHITE);
        cleanBox.setChecked(getSharedPreferences("cam", MODE_PRIVATE).getBoolean("pdfClean", false));
        cleanBox.setOnCheckedChangeListener((c, on) ->
        {
                getSharedPreferences("cam", MODE_PRIVATE).edit().putBoolean("pdfClean", on).apply();
                requestEstimate();
        });
        bottom.addView(cleanBox);
        makeBtn = chip("");
        makeBtn.setTextSize(16);
        makeBtn.setTypeface(Typeface.DEFAULT_BOLD);
        makeBtn.setOnClickListener(v -> make());
        LinearLayout.LayoutParams ml = new LinearLayout.LayoutParams(-1, px(52));
        ml.topMargin = px(6);
        // PDF 만들기 + 고른 사진에서 AI용 텍스트 뽑기
        LinearLayout br = new LinearLayout(this);
        textBtn = chip("AI 텍스트");
        textBtn.setTextSize(15);
        textBtn.setTypeface(Typeface.DEFAULT_BOLD);
        textBtn.setOnClickListener(v -> extractText());
        br.addView(makeBtn, new LinearLayout.LayoutParams(0, -1, 2));
        LinearLayout.LayoutParams tbl = new LinearLayout.LayoutParams(0, -1, 1);
        tbl.leftMargin = px(6);
        br.addView(textBtn, tbl);
        bottom.addView(br, ml);
        root.addView(bottom);

        setLevel(level);
        applyFilter();
        return root;
    }

    private void setLevel(int l) {
        level = l;
        getSharedPreferences("cam", MODE_PRIVATE).edit().putInt("pdfLevel", l).apply();
        for (int i = 0; i < levelChips.length; i++) styleChip(levelChips[i], i == l);
        refreshSizes();
        cleanBox.setEnabled(l != PdfBuild.BW);
        cleanBox.setAlpha(l == PdfBuild.BW ? 0.4f : 1f);
    }

    // ───────── 사진 불러오기 (이 앱이 저장한 사진만 보임) ─────────

    private void load() {
        worker.execute(() -> {
            List<Item> list = new ArrayList<>();
            String[] cols = {MediaStore.Images.Media._ID, MediaStore.Images.Media.RELATIVE_PATH};
            String sel = MediaStore.Images.Media.RELATIVE_PATH + " LIKE ? OR "
                    + MediaStore.Images.Media.RELATIVE_PATH + " LIKE ?";
            String[] args = {"DCIM/Camera%", "DCIM/범위촬영%"};
            try (Cursor c = getContentResolver().query(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cols, sel, args,
                    MediaStore.Images.Media.DATE_ADDED + " DESC")) {
                if (c != null) {
                    while (c.moveToNext()) {
                        Item it = new Item();
                        it.id = c.getLong(0);
                        String path = c.getString(1);
                        it.range = path != null && path.contains("범위촬영");
                        it.uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, it.id);
                        list.add(it);
                    }
                }
            } catch (Exception ignored) { }
            ui.post(() -> {
                all.clear();
                all.addAll(list);
                applyFilter();
            });
        });
    }

    private void applyFilter() {
        for (int i = 0; i < filterChips.length; i++) styleChip(filterChips[i], i == filter);
        shown.clear();
        for (Item it : all) {
            if (filter == F_PHOTO && it.range) continue;
            if (filter == F_RANGE && !it.range) continue;
            shown.add(it);
        }
        adapter.notifyDataSetChanged();
        emptyText.setVisibility(shown.isEmpty() ? View.VISIBLE : View.GONE);
        refreshButtons();
    }

    private void togglePick(long id) {
        if (picked.contains(id)) picked.remove(id);
        else picked.add(id);
        adapter.notifyDataSetChanged();
        refreshButtons();
    }

    private void toggleAll() {
        boolean allOn = !shown.isEmpty();
        for (Item it : shown) if (!picked.contains(it.id)) { allOn = false; break; }
        if (allOn) { for (Item it : shown) picked.remove(it.id); }
        else {
            // 찍은 순서(오래된 것부터)대로 쪽 번호
            for (int i = shown.size() - 1; i >= 0; i--) if (!picked.contains(shown.get(i).id)) picked.add(shown.get(i).id);
        }
        adapter.notifyDataSetChanged();
        refreshButtons();
    }

    private void refreshButtons() {
        int n = picked.size();
        makeBtn.setText(n == 0 ? "사진을 눌러 고르세요 (고른 순서대로 쪽이 됨)" : "PDF 만들기 (" + n + "장)");
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(px(14));
        g.setColor(n == 0 ? 0xFF3A3A40 : 0xFF2F6BFF);
        makeBtn.setBackground(g);
        makeBtn.setTextColor(n == 0 ? 0xFF9A9AA0 : Color.WHITE);
        if (n > 0) makeBtn.setTextSize(16); else makeBtn.setTextSize(13);
        textBtn.setVisibility(n > 0 ? View.VISIBLE : View.GONE);
        GradientDrawable tg = new GradientDrawable();
        tg.setCornerRadius(px(14));
        tg.setColor(0xFF7A4DFF);
        textBtn.setBackground(tg);
        boolean allOn = !shown.isEmpty();
        for (Item it : shown) if (!picked.contains(it.id)) { allOn = false; break; }
        selectAllBtn.setText(allOn ? "선택 해제" : "전체 선택");
        requestEstimate();
    }

    // ───────── 압축 정도별 예상 크기 ─────────

    private long perPageBytes(int l) {
        if (perPage != null && perPage[l] > 0) return perPage[l];
        return PdfBuild.TYPICAL_KB[l] * 1024L;
    }

    /** 칩 아래 쪽당 크기, 설명 줄에 고른 장수 기준 예상 크기 표시 */
    private void refreshSizes() {
        if (levelChips == null || levelDesc == null) return;
        for (int i = 0; i < levelChips.length; i++) {
            levelChips[i].setText(PdfBuild.NAMES[i] + "\n쪽당 " + size(perPageBytes(i)));
        }
        int n = picked.size();
        StringBuilder sb = new StringBuilder(PdfBuild.DESC[level]);
        if (n == 0) {
            sb.append("\n예상: 10장 약 ").append(size(perPageBytes(level) * 10 + 1024))
              .append(" · 100장 약 ").append(size(perPageBytes(level) * 100 + 1024))
              .append("\n(일반 문서 사진 기준 추정)");
        } else {
            sb.append("\n예상: ").append(n).append("장 약 ").append(size(perPageBytes(level) * n + 1024));
            if (estimating) sb.append("\n(고른 사진으로 다시 계산 중…)");
            else if (perPage != null) sb.append("\n(고른 사진 ").append(Math.min(2, n)).append("장을 실제 압축해 본 추정)");
            else sb.append("\n(일반 문서 사진 기준 추정)");
        }
        levelDesc.setText(sb.toString());
    }

    /** 고른 사진 앞의 2장을 실제로 압축해 보고 쪽당 크기를 다시 계산 */
    private void requestEstimate() {
        if (cleanBox == null) return;
        final boolean clean = cleanBox.isChecked();
        List<Uri> samples = new ArrayList<>();
        StringBuilder key = new StringBuilder(clean ? "c" : "n");
        for (int i = 0; i < Math.min(2, picked.size()); i++) {
            long id = picked.get(i);
            key.append(',').append(id);
            samples.add(ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id));
        }
        String k = key.toString();
        if (k.equals(estKey)) { refreshSizes(); return; }
        estKey = k;
        final int gen = ++estGen;
        if (samples.isEmpty()) {
            perPage = null;
            estimating = false;
            refreshSizes();
            return;
        }
        estimating = true;
        refreshSizes();
        est.execute(() -> {
            if (gen != estGen) return;
            long[] r = PdfBuild.estimatePerPage(getContentResolver(), samples, clean);
            ui.post(() -> {
                if (gen != estGen) return;
                estimating = false;
                if (r != null) perPage = r;
                refreshSizes();
            });
        });
    }

    /** 고른 사진들(고른 순서 = 쪽 순서)을 글자 인식해서 AI용 텍스트 한 파일로 */
    private void extractText() {
        if (picked.isEmpty()) return;
        java.util.ArrayList<Uri> uris = new java.util.ArrayList<>();
        for (long id : picked) uris.add(ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id));
        Intent i = new Intent(this, DocTextActivity.class);
        i.putParcelableArrayListExtra(DocTextActivity.EXTRA_PHOTOS, uris);
        startActivity(i);
    }

    // ───────── PDF 만들기 ─────────

    private static final int SAVE_AS = 21;
    private String pendingName;

    /** 저장 전에 문서 이름을 정하고, 저장 폴더를 고르게 함 */
    private void make() {
        if (picked.isEmpty()) return;
        String def = getSharedPreferences("cam", MODE_PRIVATE).getString("pdfLastName", "");
        String auto = "무음카메라_" + new SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(new Date());
        android.widget.EditText et = new android.widget.EditText(this);
        et.setSingleLine(true);
        et.setText(auto);
        et.setSelectAllOnFocus(true);
        et.setHint(def.isEmpty() ? "문서 이름" : "예: " + def);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(px(20), px(8), px(20), 0);
        TextView lab = new TextView(this);
        lab.setText("문서 이름 (.pdf는 자동으로 붙음)");
        lab.setTextSize(13);
        box.addView(lab);
        box.addView(et);
        TextView hint = new TextView(this);
        hint.setText("· 기본 폴더: 다운로드 > 무음카메라\n· '폴더 선택'을 누르면 원하는 폴더를 고르고 이름도 다시 바꿀 수 있음");
        hint.setTextSize(12);
        hint.setPadding(0, px(8), 0, 0);
        box.addView(hint);
        AlertDialog d = new AlertDialog.Builder(this)
                .setTitle("PDF 저장 (" + picked.size() + "장)")
                .setView(box)
                .setPositiveButton("기본 폴더에 저장", (x, w) -> build(cleanName(et.getText().toString(), auto), null))
                .setNeutralButton("폴더 선택", (x, w) -> chooseFolder(cleanName(et.getText().toString(), auto)))
                .setNegativeButton("취소", null)
                .create();
        d.show();
        et.requestFocus();
    }

    private static String cleanName(String s, String fallback) {
        s = s == null ? "" : s.trim().replaceAll("[\\\\/:*?\"<>|]", "_");
        if (s.toLowerCase(Locale.ROOT).endsWith(".pdf")) s = s.substring(0, s.length() - 4).trim();
        if (s.isEmpty()) s = fallback;
        return s + ".pdf";
    }

    /** 시스템 파일 선택기: 저장할 폴더를 고르고 이름도 거기서 고칠 수 있음. 지난번 폴더에서 시작 */
    private void chooseFolder(String name) {
        pendingName = name;
        Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("application/pdf");
        i.putExtra(Intent.EXTRA_TITLE, name);
        String last = getSharedPreferences("cam", MODE_PRIVATE).getString("pdfLastFolder", null);
        if (last != null) i.putExtra(android.provider.DocumentsContract.EXTRA_INITIAL_URI, Uri.parse(last));
        try {
            startActivityForResult(i, SAVE_AS);
        } catch (Exception e) {
            build(name, null); // 파일 선택기가 없으면 기본 폴더로
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != SAVE_AS || res != RESULT_OK || data == null || data.getData() == null) return;
        Uri target = data.getData();
        getSharedPreferences("cam", MODE_PRIVATE).edit().putString("pdfLastFolder", target.toString()).apply();
        String shown = PdfShrink.displayName(getContentResolver(), target);
        build(shown == null || shown.isEmpty() ? pendingName : shown, target);
    }

    private void build(String name, Uri target) {
        if (picked.isEmpty()) return;
        getSharedPreferences("cam", MODE_PRIVATE).edit().putString("pdfLastName", name.replaceAll("\\.pdf$", "")).apply();
        List<Uri> uris = new ArrayList<>();
        for (long id : picked) uris.add(ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id));
        final int lv = level;
        final boolean clean = cleanBox.isChecked() && lv != PdfBuild.BW;

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(px(24), px(20), px(24), px(8));
        TextView msg = new TextView(this);
        msg.setText("PDF 만드는 중… 0/" + uris.size());
        msg.setTextSize(15);
        ProgressBar bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(uris.size());
        box.addView(msg);
        box.addView(bar);
        AlertDialog dlg = new AlertDialog.Builder(this).setView(box).setCancelable(false).show();

        worker.execute(() -> {
            try {
                PdfBuild.Progress pg = (d, t) -> ui.post(() -> {
                    msg.setText("PDF 만드는 중… " + d + "/" + t);
                    bar.setProgress(d);
                });
                PdfBuild.Result r = target == null
                        ? PdfBuild.make(this, uris, lv, clean, name, pg)
                        : PdfBuild.makeTo(this, target, name, uris, lv, clean, pg);
                ui.post(() -> { dlg.dismiss(); showDone(r); });
            } catch (Exception e) {
                ui.post(() -> {
                    dlg.dismiss();
                    new AlertDialog.Builder(this).setTitle("만들지 못했습니다")
                            .setMessage(String.valueOf(e.getMessage())).setPositiveButton("확인", null).show();
                });
            }
        });
    }

    private static String size(long b) {
        if (b < 1024 * 1024) return String.format(Locale.US, "%.0fKB", b / 1024.0);
        return String.format(Locale.US, "%.1fMB", b / 1024.0 / 1024.0);
    }

    private void showDone(PdfBuild.Result r) {
        new AlertDialog.Builder(this)
                .setTitle("PDF 저장 완료")
                .setMessage(r.name + "\n\n" + r.pages + "쪽 · " + size(r.bytes) + "\n위치: " + r.place)
                .setPositiveButton("공유", (d, w) -> {
                    Intent s = new Intent(Intent.ACTION_SEND);
                    s.setType("application/pdf");
                    s.putExtra(Intent.EXTRA_STREAM, r.uri);
                    s.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    startActivity(Intent.createChooser(s, "PDF 보내기"));
                })
                .setNeutralButton("열기", (d, w) -> {
                    try {
                        Intent o = new Intent(Intent.ACTION_VIEW);
                        o.setDataAndType(r.uri, "application/pdf");
                        o.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                        startActivity(o);
                    } catch (Exception e) {
                        new AlertDialog.Builder(this).setMessage("PDF를 열 수 있는 앱이 없습니다")
                                .setPositiveButton("확인", null).show();
                    }
                })
                .setNegativeButton("닫기", null)
                .show();
        picked.clear();
        adapter.notifyDataSetChanged();
        refreshButtons();
    }

    // ───────── 사진 칸 ─────────

    private static class Square extends FrameLayout {
        Square(Context c) { super(c); }

        @Override
        protected void onMeasure(int w, int h) { super.onMeasure(w, w); }
    }

    private class Adapter extends BaseAdapter {
        @Override public int getCount() { return shown.size(); }
        @Override public Object getItem(int p) { return shown.get(p); }
        @Override public long getItemId(int p) { return shown.get(p).id; }

        @Override
        public View getView(int pos, View cv, ViewGroup parent) {
            Square cell;
            ImageView img;
            TextView badge, tag;
            View shade;
            if (cv == null) {
                cell = new Square(PdfActivity.this);
                img = new ImageView(PdfActivity.this);
                img.setScaleType(ImageView.ScaleType.CENTER_CROP);
                img.setBackgroundColor(0xFF2A2A2E);
                cell.addView(img, new FrameLayout.LayoutParams(-1, -1));
                shade = new View(PdfActivity.this);
                cell.addView(shade, new FrameLayout.LayoutParams(-1, -1));
                tag = new TextView(PdfActivity.this);
                tag.setTextColor(Color.WHITE);
                tag.setTextSize(10);
                tag.setPadding(px(4), px(1), px(4), px(1));
                tag.setBackgroundColor(0x99000000);
                FrameLayout.LayoutParams tl = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.LEFT);
                cell.addView(tag, tl);
                badge = new TextView(PdfActivity.this);
                badge.setGravity(Gravity.CENTER);
                badge.setTextSize(13);
                badge.setTypeface(Typeface.DEFAULT_BOLD);
                FrameLayout.LayoutParams bl = new FrameLayout.LayoutParams(px(28), px(28), Gravity.TOP | Gravity.RIGHT);
                bl.topMargin = bl.rightMargin = px(6);
                cell.addView(badge, bl);
                cell.setTag(new Object[]{img, badge, shade, tag});
            } else {
                cell = (Square) cv;
                Object[] o = (Object[]) cell.getTag();
                img = (ImageView) o[0];
                badge = (TextView) o[1];
                shade = (View) o[2];
                tag = (TextView) o[3];
            }
            Item it = shown.get(pos);
            int order = picked.indexOf(it.id);
            GradientDrawable bg = new GradientDrawable();
            bg.setShape(GradientDrawable.OVAL);
            if (order >= 0) {
                bg.setColor(0xFF2F6BFF);
                bg.setStroke(px(2), Color.WHITE);
                badge.setText(String.valueOf(order + 1));
                badge.setTextColor(Color.WHITE);
                shade.setBackgroundColor(0x552F6BFF);
            } else {
                bg.setColor(0x44000000);
                bg.setStroke(px(2), Color.WHITE);
                badge.setText("");
                shade.setBackgroundColor(0);
            }
            badge.setBackground(bg);
            tag.setText(it.range ? "범위" : "사진");

            final ImageView iv = img;
            img.setTag(it.id);
            Bitmap b = cache.get(it.id);
            if (b != null) img.setImageBitmap(b);
            else {
                img.setImageDrawable(null);
                final long id = it.id;
                final Uri u = it.uri;
                thumbs.execute(() -> {
                    try {
                        Bitmap t = getContentResolver().loadThumbnail(u, new Size(px(160), px(160)), null);
                        cache.put(id, t);
                        ui.post(() -> { if (Long.valueOf(id).equals(iv.getTag())) iv.setImageBitmap(t); });
                    } catch (Exception ignored) { }
                });
            }
            return cell;
        }
    }
}
