// SPDX-License-Identifier: GPL-2.0-or-later
package com.astrobotquest.vrhost;

import android.content.SharedPreferences;
import android.content.Context;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.app.AlertDialog;
import android.os.Environment;
import android.widget.CheckBox;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.IOException;
import java.io.InputStream;
import java.io.File;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The port's settings, over the running game: four tabs. */
final class PortMenu extends FrameLayout {
    private final PhoneActivity activity;
    private final LinearLayout panel;
    private final float dp;
    private int tab;
    // The game's files of one language are named like text_begin__lang_us.jxm.
    private static final Pattern LANGUAGE = Pattern.compile("__lang_([a-z]{2,8})\\.");
    private Map<String, List<File>> languages;
    private final Set<String> marked = new HashSet<>();
    private boolean scanning;

    PortMenu(PhoneActivity activity) {
        super(activity);
        this.activity = activity;
        dp = getResources().getDisplayMetrics().density;
        setBackgroundColor(0x55000000);
        // A touch beside the panel closes the menu.
        setOnClickListener(v -> setVisibility(GONE));
        panel = new LinearLayout(activity);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setClickable(true);
        panel.setPadding(px(12), px(8), px(12), px(8));
        panel.setBackground(box(0xE0101018));
        int width = Math.round(getResources().getDisplayMetrics().widthPixels * .72f);
        LayoutParams place = new LayoutParams(width, LayoutParams.MATCH_PARENT, Gravity.CENTER);
        place.setMargins(0, px(12), 0, px(12));
        addView(panel, place);
        setVisibility(GONE);
    }

    void open() {
        languages = null;
        marked.clear();
        build();
        setVisibility(VISIBLE);
    }

    private int px(int value) {
        return Math.round(value * dp);
    }

    private GradientDrawable box(int color) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(10 * dp);
        return shape;
    }

    private TextView label(String text, float size) {
        TextView view = new TextView(activity);
        view.setText(text);
        view.setTextSize(size);
        view.setTextColor(Color.WHITE);
        view.setPadding(px(12), px(8), px(12), px(8));
        return view;
    }

    private void build() {
        panel.removeAllViews();
        LinearLayout tabs = new LinearLayout(activity);
        String[] icons = {"tab_display", "tab_accessibility", "tab_about", null};
        String[] names = {activity.text("Экран", "Display"),
                activity.text("Доступность", "Accessibility"),
                activity.text("Об авторах", "Credits"),
                activity.text("Файлы", "Files")};
        for (int i = 0; i < 4; i++) {
            LinearLayout button = new LinearLayout(activity);
            button.setGravity(Gravity.CENTER);
            button.setPadding(px(4), px(6), px(4), px(6));
            if (i == tab) button.setBackground(box(0x553399FF));
            ImageView image = new ImageView(activity);
            if (icons[i] != null) {
                try (InputStream in = activity.getAssets().open(icons[i] + ".png")) {
                    image.setImageBitmap(BitmapFactory.decodeStream(in));
                } catch (IOException ignored) {
                    // The name is enough.
                }
                button.addView(image, new LinearLayout.LayoutParams(px(20), px(20)));
            }
            button.addView(label(names[i], 12));
            final int chosen = i;
            button.setOnClickListener(v -> {
                tab = chosen;
                build();
            });
            tabs.addView(button, new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        }
        panel.addView(tabs);

        ScrollView scroll = new ScrollView(activity);
        LinearLayout rows = new LinearLayout(activity);
        rows.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(rows);
        panel.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1));
        if (tab == 0) {
            row(rows, activity.text("Лимит FPS", "FPS limit"), "" + activity.fpsLimit,
                    () -> activity.fpsLimit = activity.fpsLimit == 30 ? 45
                            : activity.fpsLimit == 45 ? 60 : 30);
            row(rows, activity.text("Показывать FPS", "Show FPS"), onOff(activity.showFps),
                    () -> activity.showFps = !activity.showFps);
            row(rows, activity.text("Режим экрана", "Screen mode"),
                    activity.zoom == 0 ? activity.text("Во весь экран", "Full screen")
                            : activity.zoom == 1 ? activity.text("Средний", "Halfway")
                            : activity.text("Размытые поля", "Blurred sides"),
                    () -> activity.zoom = activity.zoom == 2 ? 0 : 2);
            row(rows, activity.text("Разрешение (после перезапуска)",
                    "Resolution (requires restart)"),
                    activity.renderScale == 100 ? "100% (816×870)"
                            : activity.renderScale == 80 ? "80% (656×696)" : "65% (528×568)",
                    () -> activity.renderScale = activity.renderScale == 100 ? 80
                            : activity.renderScale == 80 ? 65 : 100);
            // The game's TV picture: its frames are taken and dropped, never drawn.
            row(rows, activity.text("LAN ТВ-экран — недоступно на данном устройстве",
                    "LAN TV Screen — Unavailable on this device"), "—", () -> {});
            View tv = rows.getChildAt(rows.getChildCount() - 1);
            tv.setEnabled(false);
            tv.setAlpha(0.4f);
        } else if (tab == 1) {
            row(rows, activity.text("Язык", "Language"), activity.text("Русский", "English"),
                    () -> activity.language = "ru".equals(activity.language) ? "en" : "ru");
            rows.addView(label(activity.text("Язык самой игры сменится после перезапуска.",
                    "The game's own language changes after a restart."), 12));
            row(rows, activity.text("Автоповорот камеры за Астро", "Auto-follow Astro"),
                    onOff(activity.autoFollow), () -> activity.autoFollow = !activity.autoFollow);
            row(rows, activity.text("Гироскоп (камера и прицел)",
                    "Gyroscope (Camera & Aim)"),
                    onOff(activity.gyro), () -> activity.gyro = !activity.gyro);
            // Leaning is part of the gyroscope: greyed out, and kept as it was, while that is off.
            row(rows, activity.text("Наклон камеры гироскопом", "Gyro Lean"),
                    activity.gyro ? onOff(activity.gyroLean)
                            : activity.text("Недоступно", "Unavailable"),
                    () -> { if (activity.gyro) activity.gyroLean = !activity.gyroLean; });
            if (!activity.gyro) {
                View lean = rows.getChildAt(rows.getChildCount() - 1);
                lean.setEnabled(false);
                lean.setAlpha(0.4f);
            }
            row(rows, activity.text("Обзор пальцем", "Touch look"), onOff(activity.touchLook),
                    () -> activity.touchLook = !activity.touchLook);
            row(rows, activity.text("Вибрация от звука геймпада", "Controller sound haptics"),
                    onOff(activity.haptics), () -> activity.haptics = !activity.haptics);
            row(rows, activity.text("Сила вибрации", "Strength"),
                    activity.strength == 0 ? activity.text("Мягкая", "Soft")
                            : activity.strength == 1 ? activity.text("Средняя", "Medium")
                            : activity.text("Сильная", "Strong"),
                    () -> activity.strength = (activity.strength + 1) % 3);
        } else if (tab == 2) {
            rows.addView(label("AstroMobile", 20));
            rows.addView(label(activity.text(
                    "Порт сделан на одном телефоне POCO F6 при помощи Claude и Google Gemini.",
                    "Made on a single POCO F6 phone with the help of Claude and Google Gemini."),
                    14));
            rows.addView(label(activity.text("Благодарности", "Thanks"), 17));
            rows.addView(label("AstroQuest (bigmak94)\nshadPS4\nMesa Turnip", 14));
            rows.addView(label("Special Thanks", 17));
            rows.addView(label(activity.text("Моему другу\nЛюбимым композиторам",
                    "To my friend\nTo my favourite composers"), 14));
        } else {
            files(rows);
        }
        TextView close = label(activity.text("Закрыть", "Close"), 15);
        close.setGravity(Gravity.CENTER);
        close.setBackground(box(0x33FFFFFF));
        close.setOnClickListener(v -> setVisibility(View.GONE));
        panel.addView(close);
    }

    /** Language files of the game that may be deleted, and where mods are to go. */
    private void files(LinearLayout rows) {
        rows.addView(label(activity.text("Языковые файлы игры", "The game's language files"), 16));
        if (languages == null) {
            rows.addView(label(activity.text("Ищу...", "Searching..."), 14));
            scan();
        } else if (languages.isEmpty()) {
            rows.addView(label(activity.text("Отдельных языковых файлов не найдено.",
                    "No separate language files were found."), 14));
        } else {
            for (Map.Entry<String, List<File>> entry : languages.entrySet()) {
                String code = entry.getKey();
                long bytes = 0;
                for (File file : entry.getValue()) bytes += file.length();
                // English is what the game falls back on; the chosen language is in use.
                boolean needed = code.equals("us") || code.equals("en") || code.equals("gb")
                        || code.equals(activity.language);
                CheckBox box = new CheckBox(activity);
                box.setTextColor(needed ? 0x88FFFFFF : Color.WHITE);
                box.setText(String.format("%s: %.1f %s%s", code, bytes / 1048576f,
                        activity.text("МБ", "MB"),
                        needed ? activity.text(" (нужен)", " (needed)") : ""));
                box.setEnabled(!needed);
                box.setChecked(marked.contains(code));
                box.setOnCheckedChangeListener((view, on) -> {
                    if (on) marked.add(code);
                    else marked.remove(code);
                });
                rows.addView(box);
            }
            TextView delete = label(activity.text("Удалить выбранные", "Delete selected"), 15);
            delete.setBackground(box(0x55CC3333));
            delete.setOnClickListener(v -> confirm());
            rows.addView(delete);
        }
        mods(rows);
    }

    /** The mods found, each with its switch. */
    private void mods(LinearLayout rows) {
        rows.addView(label(activity.text("Моды (после перезапуска)",
                "Mods (requires restart)"), 16));
        SharedPreferences prefs = activity.getPreferences(Context.MODE_PRIVATE);
        List<File> found = Mods.list(new File(Environment.getExternalStorageDirectory(),
                "AstroMobile"));
        if (found.isEmpty()) {
            rows.addView(label(activity.text(
                    "Модов нет. Каждый мод кладите в свою папку: AstroMobile/mods/Название/data/...",
                    "No mods. Put each in its own folder: AstroMobile/mods/Name/data/..."), 14));
        }
        for (File mod : found) {
            String key = "mod:" + mod.getName();
            row(rows, mod.getName(), onOff(prefs.getBoolean(key, true)),
                    () -> prefs.edit().putBoolean(key, !prefs.getBoolean(key, true)).apply());
        }
    }

    private void scan() {
        if (scanning) return;
        scanning = true;
        new Thread(() -> {
            Map<String, List<File>> found = new TreeMap<>();
            walk(new File(Environment.getExternalStorageDirectory(),
                    "AstroMobile/games/CUSA12392"), found);
            post(() -> {
                scanning = false;
                languages = found;
                if (tab == 3) build();
            });
        }).start();
    }

    private static void walk(File folder, Map<String, List<File>> found) {
        File[] files = folder.listFiles();
        if (files == null) return;
        for (File file : files) {
            if (file.isDirectory()) {
                walk(file, found);
            } else {
                Matcher match = LANGUAGE.matcher(file.getName());
                if (match.find()) {
                    found.computeIfAbsent(match.group(1), code -> new ArrayList<>()).add(file);
                }
            }
        }
    }

    private void confirm() {
        if (marked.isEmpty() || languages == null) return;
        List<File> doomed = new ArrayList<>();
        for (String code : marked) {
            if (!code.equals(activity.language) && languages.containsKey(code)) {
                doomed.addAll(languages.get(code));
            }
        }
        new AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(activity.text("Удалить языки: ", "Delete languages: ")
                        + String.join(", ", marked))
                .setMessage(activity.text("Файлов: ", "Files: ") + doomed.size() + "\n"
                        + activity.text("Вернуть их можно будет только из вашей копии игры.",
                                "Only your own copy of the game can bring them back."))
                .setNegativeButton(activity.text("Отмена", "Cancel"), null)
                .setPositiveButton(activity.text("Удалить", "Delete"), (dialog, which) -> {
                    for (File file : doomed) file.delete();
                    marked.clear();
                    languages = null;
                    build();
                })
                .show();
    }

    private String onOff(boolean on) {
        return on ? activity.text("Вкл", "On") : activity.text("Выкл", "Off");
    }

    private void row(LinearLayout rows, String name, String value, Runnable change) {
        TextView view = label(name + ":  " + value, 15);
        view.setBackground(box(0x22FFFFFF));
        view.setOnClickListener(v -> {
            change.run();
            activity.settingsChanged();
            build();
        });
        LinearLayout.LayoutParams place = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        place.topMargin = px(5);
        rows.addView(view, place);
    }
}
