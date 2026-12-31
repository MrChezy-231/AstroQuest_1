// SPDX-License-Identifier: GPL-2.0-or-later
package com.astrobotquest.vrhost;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.provider.Settings;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

import org.json.JSONException;
import org.json.JSONObject;

public class PhoneActivity extends Activity implements SensorEventListener {
    static {
        System.loadLibrary("astrophone");
    }

    private native void nativeSurface(Surface surface);
    private native void nativeLogFile(String path);
    private native int nativeFrames();
    private native boolean nativeStartCore(String loader, String runtime, String storage,
            String game, String log, String[] env);
    private native void nativeHead(float[] quat);
    private native void nativeInput(int buttons, float x, float y, boolean lean, boolean recenter,
            float aimYaw, float aimPitch, boolean touch, float touchX, float touchY,
            float lookYaw, float lookPitch, boolean follow);
    private native void nativePicture(int x, int y, int width, int height);
    private native void nativeRefreshRate(int rate);
    private native int nativePadSpeaker();
    private native void nativeGyro(boolean on);
    private native void nativeGyroLean(boolean on);
    private native int nativeRumble();
    private native float[] nativeView();
    private native String nativeMessage();
    private native void nativePause(boolean paused);
    private native void nativeStop();

    private final Handler handler = new Handler(Looper.getMainLooper());
    private SurfaceView screen;
    private Overlay overlay;
    private SensorManager sensors;
    private Vibrator vibrator;
    private volatile String status = "";
    private boolean started;
    private boolean resumed;
    // The port's settings, kept between starts.
    // 0: fill the width, 1: half way, 2: the whole picture with blurred sides.
    int zoom;
    String language;
    int fpsLimit;
    boolean showFps, autoFollow, touchLook, haptics;
    int strength;
    boolean gyroLean;
    boolean gyro;
    // The scene's size in percent of the console's smallest; taken up at the next start.
    int renderScale;
    private PortMenu menu;
    private boolean asking;
    private int fps, countedFrames;
    private long countedSince;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        sensors = (SensorManager) getSystemService(Context.SENSOR_SERVICE);
        vibrator = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
        SharedPreferences prefs = getPreferences(MODE_PRIVATE);
        zoom = prefs.getInt("zoom16", 2);
        language = prefs.getString("lang", null);
        fpsLimit = prefs.getInt("fps", 60);
        showFps = prefs.getBoolean("showFps", false);
        autoFollow = prefs.getBoolean("follow", false);
        touchLook = prefs.getBoolean("touchLook", false);
        haptics = prefs.getBoolean("haptics", true);
        strength = prefs.getInt("strength", 1);
        gyro = prefs.getBoolean("gyro", true);
        gyroLean = prefs.getBoolean("gyroLean", true);
        renderScale = prefs.getInt("renderScale", 100);
        nativeRefreshRate(fpsLimit * 2);
        nativeGyro(gyro);
        nativeGyroLean(gyroLean);
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        screen = new SurfaceView(this);
        screen.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override public void surfaceCreated(SurfaceHolder holder) {}
            @Override public void surfaceChanged(SurfaceHolder holder, int f, int w, int h) {
                nativeSurface(holder.getSurface());
            }
            @Override public void surfaceDestroyed(SurfaceHolder holder) {
                nativeSurface(null);
            }
        });
        overlay = new Overlay(this);
        root.addView(screen, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        root.addView(overlay);
        menu = new PortMenu(this);
        root.addView(menu);
        setContentView(root);
        handler.post(this::tick);
        handler.post(this::vibrate);
    }

    String text(String russian, String english) {
        return "en".equals(language) ? english : russian;
    }

    /** Writes the settings down and puts into effect what can change while the game runs. */
    void settingsChanged() {
        getPreferences(MODE_PRIVATE).edit().putInt("zoom16", zoom).putString("lang", language)
                .putInt("fps", fpsLimit).putBoolean("showFps", showFps)
                .putBoolean("follow", autoFollow).putBoolean("touchLook", touchLook)
                .putBoolean("haptics", haptics).putInt("strength", strength)
                .putBoolean("gyro", gyro)
                .putBoolean("gyroLean", gyroLean).putInt("renderScale", renderScale).apply();
        nativeRefreshRate(fpsLimit * 2);
        nativeGyro(gyro);
        nativeGyroLean(gyroLean);
        overlay.settingsChanged();
    }

    private void hideBars() {
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
    }

    private void askLanguage() {
        asking = true;
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Язык / Language")
                .setCancelable(false)
                .setItems(new String[] {"Русский", "English"}, (dialog, which) -> {
                    language = which == 0 ? "ru" : "en";
                    settingsChanged();
                    showInstructions();
                })
                .show();
    }

    private void showInstructions() {
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(text("Как играть", "How to play"))
                .setCancelable(false)
                .setMessage(text(
                        "Поворачивайте телефон, чтобы осматриваться.\n\n"
                        + "Кнопка с тремя полосками:\n"
                        + "• одно нажатие: пауза игры\n"
                        + "• два нажатия: настройки порта\n"
                        + "• удержание полсекунды: камера снова смотрит прямо\n\n"
                        + "Папка с игрой: AstroMobile/games/CUSA12392",
                        "Turn the phone to look around.\n\n"
                        + "The button with three lines:\n"
                        + "• one tap: the game's pause menu\n"
                        + "• two taps: the port's settings\n"
                        + "• hold half a second: the camera looks ahead again\n\n"
                        + "Game folder: AstroMobile/games/CUSA12392"))
                .setPositiveButton("OK", (dialog, which) -> {
                    asking = false;
                    hideBars();
                    begin();
                })
                .show();
    }

    /** Asks for what is missing, then starts the game, once. */
    private void begin() {
        if (asking || started) return;
        if (language == null) {
            askLanguage();
        } else if (!Environment.isExternalStorageManager()) {
            status = text("Разрешите доступ ко всем файлам и вернитесь",
                    "Allow access to all files, then come back");
            startActivity(new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.parse("package:" + getPackageName())));
        } else {
            started = true;
            // The game listens for blowing. The emulator keeps trying to open the microphone,
            // so it may be allowed at any moment.
            if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[] {android.Manifest.permission.RECORD_AUDIO}, 1);
            }
            new Thread(this::setUpAndStart).start();
        }
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        Sensor sensor = sensors.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR);
        if (sensor != null) sensors.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME);
        hideBars();
        nativePause(false);
        begin();
    }

    @Override protected void onPause() {
        super.onPause();
        resumed = false;
        sensors.unregisterListener(this);
        nativePause(true);
    }

    @Override protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        nativeStop();
        super.onDestroy();
    }

    private void setUpAndStart() {
        try {
            File base = new File(Environment.getExternalStorageDirectory(), "AstroMobile");
            File eboot = new File(base, "games/CUSA12392/eboot.bin");
            File data = new File(base, "data");
            File cache = new File(base, "cache");
            new File(base, "games").mkdirs();
            new File(data, "shadPS4/sys_modules").mkdirs();
            new File(cache, "mesa").mkdirs();
            nativeLogFile(new File(base, "host.log").getAbsolutePath());
            if (!eboot.isFile()) {
                status = text("Положите папку игры в AstroMobile/games/CUSA12392 и перезапустите",
                        "Put the game folder into AstroMobile/games/CUSA12392, then restart");
                return;
            }
            status = text("Устанавливаю эмулятор...", "Installing the emulator...");
            File runtime = new File(getFilesDir(), "runtime");
            RuntimeInstaller.install(this, runtime);
            File config = new File(data, "shadPS4/config.json");
            configure(config);
            SharedPreferences prefs = getPreferences(MODE_PRIVATE);
            Mods.apply(base, name -> prefs.getBoolean("mod:" + name, true));
            List<String> env = new ArrayList<>();
            env.add("XDG_DATA_HOME=" + data);
            env.add("XDG_CACHE_HOME=" + cache);
            env.add("MESA_SHADER_CACHE_DIR=" + new File(cache, "mesa"));
            env.add("SHADPS4_VR_REFRESH_RATE=120");
            env.add("SHADPS4_VR_PACE=2");
            // The language of the console, which the game speaks.
            env.add("SHADPS4_CONSOLE_LANGUAGE=" + language);
            // The smallest scene (816x870 an eye), for 60 frames a second.
            env.add("SHADPS4_VR_LARGEST_SIZE=3");
            if (renderScale < 100) {
                // The width of the game's largest eye picture, 1440 on the console; every size
                // shrinks with it: 656x696 at 80 percent, 528x568 at 65.
                env.add("SHADPS4_TITLE_EYE_WIDTH=" + 1440 * renderScale / 100);
            }
            // The eye pictures handed to the headset (1440x1536 on the console): the phone shows
            // 960x1080 of one, so 960x1024 at 100 percent. The scene's own size stays.
            env.add("SHADPS4_TITLE_EYE_PICTURE_WIDTH=" + 960 * renderScale / 100);
            // Experiment: the right eye's scene is not drawn. The phone shows the left eye only.
            env.add("SHADPS4_DBG_SKIP_SECOND_EYE=1");
            // Nor is its picture prepared or copied for the screen.
            env.add("SHADPS4_FLAT_SCREEN=1");
            env.add("SHADPS4_FRAME_STATS=1");
            status = text("Запускаю игру...", "Starting the game...");
            File storage = new File(getFilesDir(), "core");
            storage.mkdirs();
            nativeStartCore(getApplicationInfo().nativeLibraryDir + "/libastro_ld.so",
                    runtime.getAbsolutePath(), storage.getAbsolutePath(), eboot.getAbsolutePath(),
                    new File(base, "core.log").getAbsolutePath(), env.toArray(new String[0]));
        } catch (IOException e) {
            status = text("Ошибка установки: ", "Setup failed: ") + e.getMessage();
        }
    }

    /** Sets what the port needs in the emulator's settings and leaves the rest as it is. */
    private void configure(File file) throws IOException {
        try {
            JSONObject all = new JSONObject();
            if (file.exists()) {
                try {
                    all = new JSONObject(new String(Files.readAllBytes(file.toPath()),
                            StandardCharsets.UTF_8));
                } catch (JSONException damaged) {
                    // Written anew below.
                }
            }
            JSONObject vulkan = all.optJSONObject("Vulkan");
            if (vulkan == null) {
                vulkan = new JSONObject();
                all.put("Vulkan", vulkan);
            }
            vulkan.put("pipeline_cache_enabled", true);
            vulkan.put("vkvalidation_core_enabled", false);
            Files.write(file.toPath(), all.toString(2).getBytes(StandardCharsets.UTF_8));
        } catch (JSONException e) {
            throw new IOException(e);
        }
    }

    private void buzz(int power) {
        if (resumed && power > 0) {
            vibrator.vibrate(VibrationEffect.createOneShot(40, power));
        }
    }

    /** About thirty times a second: the game's motors, and the controller's speaker felt. */
    private void vibrate() {
        int motors = Math.min(255, nativeRumble());
        int peak = nativePadSpeaker();
        int sound = 0;
        // Below this the speaker is as good as silent.
        if (haptics && peak > 700) {
            float scale = strength == 0 ? .3f : strength == 1 ? .6f : 1f;
            sound = Math.max(1, Math.min(255,
                    Math.round(255 * scale * (float) Math.sqrt(peak / 32767f))));
        }
        buzz(motors);
        if (sound > 0) {
            // The sound itself waits in its buffer for about this long before it is heard.
            final int felt = sound;
            handler.postDelayed(() -> buzz(Math.max(felt, motors)), 150);
        }
        handler.postDelayed(this::vibrate, 30);
    }

    /** Twenty times a second: picture shape, frame count, errors. */
    private void tick() {
        float[] view = nativeView();
        View root = (View) screen.getParent();
        if (root.getHeight() > 0) {
            // view[2] is the picture's width over its height; it is never stretched, only
            // enlarged until what sticks out at the top and bottom is cut off.
            float whole = Math.min(root.getWidth(), root.getHeight() * view[2]);
            float share = zoom == 0 ? 1f : zoom == 1 ? .5f : 0f;
            int width = Math.round(whole + (root.getWidth() - whole) * share);
            int height = Math.round(width / view[2]);
            nativePicture((root.getWidth() - width) / 2, (root.getHeight() - height) / 2,
                    width, height);
            overlay.crossX = (root.getWidth() - width) / 2f + width * view[0];
            overlay.crossY = (root.getHeight() - height) / 2f + height * view[1];
        }
        String message = nativeMessage();
        if (view[3] > 0) status = "";
        overlay.status = message.isEmpty() ? status
                : message + text(" (см. AstroMobile/core.log)", " (see AstroMobile/core.log)");
        int frames = nativeFrames();
        if (frames < 0) {
            overlay.status = text("кадров ", "frames ") + -frames
                    + text(": картинка пока чёрная", ": picture is still black");
        }
        long now = SystemClock.uptimeMillis();
        if (now - countedSince >= 1000) {
            fps = Math.round((Math.abs(frames) - countedFrames) * 1000f / (now - countedSince));
            countedFrames = Math.abs(frames);
            countedSince = now;
        }
        overlay.invalidate();
        handler.postDelayed(this::tick, 50);
    }

    @Override public void onSensorChanged(SensorEvent event) {
        float[] m = new float[9];
        SensorManager.getRotationMatrixFromVector(m, event.values);
        // Head axes (right, up, towards the player) are the screen's axes, which in landscape
        // are the device's turned by a quarter.
        int turned = getWindowManager().getDefaultDisplay().getRotation();
        float sign = turned == Surface.ROTATION_270 ? 1 : -1;
        float[] right = {sign * m[1], sign * m[4], sign * m[7]};
        float[] up = {-sign * m[0], -sign * m[3], -sign * m[6]};
        float[] back = {m[2], m[5], m[8]};
        // The world: Android has z upwards, the game y.
        float[][] r = {
            {right[0], up[0], back[0]},
            {right[2], up[2], back[2]},
            {-right[1], -up[1], -back[1]},
        };
        nativeHead(quaternion(r));
    }

    private static float[] quaternion(float[][] r) {
        float w = (float) Math.sqrt(Math.max(0, 1 + r[0][0] + r[1][1] + r[2][2])) / 2;
        float x = (float) Math.sqrt(Math.max(0, 1 + r[0][0] - r[1][1] - r[2][2])) / 2;
        float y = (float) Math.sqrt(Math.max(0, 1 - r[0][0] + r[1][1] - r[2][2])) / 2;
        float z = (float) Math.sqrt(Math.max(0, 1 - r[0][0] - r[1][1] + r[2][2])) / 2;
        x = Math.copySign(x, r[2][1] - r[1][2]);
        y = Math.copySign(y, r[0][2] - r[2][0]);
        z = Math.copySign(z, r[1][0] - r[0][1]);
        return new float[] {x, y, z, w};
    }

    @Override public void onAccuracyChanged(Sensor sensor, int accuracy) {}

    /** The buttons, the stick and the crosshair. */
    final class Overlay extends View {
        float crossX, crossY;
        String status = "";
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        // cross, circle, options, lean; places as parts of width and height.
        private final float[][] spots = {
            {.83f, .79f}, {.91f, .56f}, {.93f, .12f}, {.07f, .12f}, {.17f, .12f}, {.72f, .64f}};
        private final String[] names = {"X", "O", "OPT", "LEAN", "ZOOM", "[]"};
        private final Bitmap[] icons = new Bitmap[6];
        private Bitmap stickIcon;
        private float lookYaw, lookPitch;
        // The options button: a tap, two taps and a long hold mean different things.
        private int optId = -1;
        private boolean optPulse, optLong, tapPending, secondTap;
        private final Runnable optHold = () -> {
            optLong = true;
            aimYaw = aimPitch = lookYaw = lookPitch = 0;
            recentering = true;
            send();
            vibrator.vibrate(VibrationEffect.createOneShot(40, VibrationEffect.DEFAULT_AMPLITUDE));
        };
        private final Runnable optTap = () -> {
            tapPending = false;
            optPulse = true;
            send();
            postDelayed(() -> {
                optPulse = false;
                send();
            }, 150);
        };
        private final boolean[] down = new boolean[6];
        private final RectF pad = new RectF();
        private float startX, startY;
        private boolean touching, moved, click, recentering;
        private long touchStarted;
        private float stickX, stickY, aimYaw, aimPitch, lastX, lastY, touchX, touchY;
        private int stickId = -1, aimId = -1, touchId = -1;

        Overlay(Context context) {
            super(context);
            String[] files = {"btn_cross", "btn_circle", "btn_opt", "btn_lean", "btn_zoom", "btn_square"};
            for (int i = 0; i < files.length; i++) {
                try (InputStream in = context.getAssets().open(files[i] + ".png")) {
                    icons[i] = whiten(BitmapFactory.decodeStream(in));
                } catch (IOException ignored) {
                    // A button without a picture is drawn with its name.
                }
            }
            try (InputStream in = context.getAssets().open("btn_stick.png")) {
                stickIcon = BitmapFactory.decodeStream(in);
            } catch (IOException ignored) {
                // Drawn as a plain circle.
            }
        }

        /** The blue lines of a drawing become white; its grey disc stays. */
        private Bitmap whiten(Bitmap source) {
            Bitmap result = source.copy(Bitmap.Config.ARGB_8888, true);
            int w = result.getWidth(), h = result.getHeight();
            int[] pixels = new int[w * h];
            result.getPixels(pixels, 0, w, 0, 0, w, h);
            for (int i = 0; i < pixels.length; i++) {
                int c = pixels[i];
                float t = Math.max(0, Math.min(1, (Color.blue(c) - Color.red(c)) / 50f));
                pixels[i] = Color.argb(Color.alpha(c),
                        Math.round(Color.red(c) + (255 - Color.red(c)) * t),
                        Math.round(Color.green(c) + (255 - Color.green(c)) * t),
                        Math.round(Color.blue(c) + (255 - Color.blue(c)) * t));
            }
            result.setPixels(pixels, 0, w, 0, 0, w, h);
            return result;
        }

        @Override protected void onSizeChanged(int w, int h, int oldW, int oldH) {
            pad.set(w * .32f, h * .70f, w * .68f, h * .96f);
        }

        private void send() {
            int buttons = (down[0] ? 0x4000 : 0) | (down[1] ? 0x2000 : 0)
                    | (optPulse ? 0x8 : 0) | (down[5] ? 0x8000 : 0) | (click ? 0x100000 : 0);
            nativeInput(buttons, stickX, stickY, down[3], recentering, aimYaw, aimPitch,
                    touching || click, touchX, touchY, lookYaw, lookPitch, autoFollow);
            recentering = false;
        }

        /** Lets go of everything, for when the menu takes the screen. */
        void release() {
            removeCallbacks(optHold);
            removeCallbacks(optTap);
            tapPending = optPulse = touching = click = false;
            optId = stickId = aimId = touchId = -1;
            java.util.Arrays.fill(down, false);
            stickX = stickY = 0;
            send();
            invalidate();
        }

        void settingsChanged() {
            if (!touchLook) lookYaw = lookPitch = 0;
            send();
            invalidate();
        }

        private float radius(int button) {
            // Cross (0) is the largest, then circle (1) and square (5).
            return getHeight() * (button == 0 ? .138f : button == 1 || button == 5 ? .10f : .08f);
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            int action = e.getActionMasked();
            int index = e.getActionIndex();
            float w = getWidth(), h = getHeight();
            boolean press = action == MotionEvent.ACTION_DOWN
                    || action == MotionEvent.ACTION_POINTER_DOWN;
            boolean release = action == MotionEvent.ACTION_UP
                    || action == MotionEvent.ACTION_POINTER_UP;
            int id = e.getPointerId(index);
            if (press) {
                float x = e.getX(index), y = e.getY(index);
                int hit = -1;
                for (int b = 0; b < 6; b++) {
                    if (Math.hypot(x - w * spots[b][0], y - h * spots[b][1]) < radius(b) * 1.2f) {
                        hit = b;
                    }
                }
                if (hit == 2 && optId < 0) {
                    optId = id;
                    optLong = false;
                    secondTap = tapPending;
                    tapPending = false;
                    removeCallbacks(optTap);
                    postDelayed(optHold, 500);
                }
                if (hit == 4) {
                    zoom = (zoom + 1) % 3;
                    PhoneActivity.this.settingsChanged();
                }
                if (hit < 0 && touchId < 0 && pad.contains(x, y)) {
                    touchId = id;
                    startX = x;
                    startY = y;
                    moved = false;
                    touchStarted = e.getEventTime();
                } else if (hit < 0 && x < w * .3f) {
                    stickId = id;
                } else if (hit < 0) {
                    aimId = id;
                    lastX = x;
                    lastY = y;
                }
            }
            java.util.Arrays.fill(down, false);
            stickX = stickY = 0;
            for (int i = 0; i < e.getPointerCount(); i++) {
                if (action == MotionEvent.ACTION_CANCEL || (release && i == index)) continue;
                int pointer = e.getPointerId(i);
                float x = e.getX(i), y = e.getY(i);
                if (pointer == stickId) {
                    stickX = clamp((x - w * .14f) / (h * .13f));
                    stickY = clamp((y - h * .78f) / (h * .13f));
                } else if (pointer == aimId) {
                    // A finger on the free right side turns the view, where that is switched
                    // on, and otherwise the controller a little.
                    if (touchLook) {
                        lookYaw -= (x - lastX) / h * 2.2f;
                        lookPitch = Math.max(-.9f,
                                Math.min(.9f, lookPitch - (y - lastY) / h * 1.6f));
                    } else {
                        aimYaw = limit(aimYaw - (x - lastX) / h * .6f);
                        aimPitch = limit(aimPitch - (y - lastY) / h * .6f);
                    }
                    lastX = x;
                    lastY = y;
                } else if (pointer == touchId) {
                    touching = true;
                    touchX = (x - pad.left) / pad.width();
                    touchY = (y - pad.top) / pad.height();
                    if (Math.hypot(x - startX, y - startY) > h * .03f) moved = true;
                } else {
                    for (int b = 0; b < 6; b++) {
                        if (Math.hypot(x - w * spots[b][0], y - h * spots[b][1])
                                < radius(b) * 1.2f) {
                            down[b] = true;
                        }
                    }
                }
            }
            if (release || action == MotionEvent.ACTION_CANCEL) {
                if (id == stickId) stickId = -1;
                if (id == aimId) aimId = -1;
                if (id == touchId) {
                    touchId = -1;
                    touching = false;
                    // A short tap presses the touchpad; a swipe only moves over it.
                    if (release && !moved && e.getEventTime() - touchStarted < 300) {
                        click = true;
                        postDelayed(() -> {
                            click = false;
                            send();
                        }, 120);
                    }
                }
            }
            boolean openMenu = false;
            if (optId >= 0 && (action == MotionEvent.ACTION_CANCEL || (release && id == optId))) {
                optId = -1;
                removeCallbacks(optHold);
                if (release && !optLong) {
                    if (secondTap) {
                        openMenu = true;
                    } else {
                        tapPending = true;
                        postDelayed(optTap, 300);
                    }
                }
            }
            send();
            if (openMenu) {
                release();
                menu.open();
            }
            invalidate();
            return true;
        }

        private float clamp(float value) {
            return Math.max(-1, Math.min(1, value));
        }

        private float limit(float value) {
            return Math.max(-.35f, Math.min(.35f, value));
        }

        @Override protected void onDraw(Canvas canvas) {
            float w = getWidth(), h = getHeight();
            paint.setStrokeWidth(3);
            paint.setColor(0x99FFFFFF);
            canvas.drawLine(crossX - 18, crossY, crossX + 18, crossY, paint);
            canvas.drawLine(crossX, crossY - 18, crossX, crossY + 18, paint);
            paint.setTextAlign(Paint.Align.CENTER);
            paint.setColor(touching ? 0x55FFFFFF : 0x2AFFFFFF);
            canvas.drawRoundRect(pad, h * .03f, h * .03f, paint);
            for (int b = 0; b < 6; b++) {
                float x = w * spots[b][0], y = h * spots[b][1], r = radius(b);
                paint.setColor(down[b] ? 0xFFFFFFFF : 0xCCFFFFFF);
                if (icons[b] != null) {
                    canvas.drawBitmap(icons[b], null, new RectF(x - r, y - r, x + r, y + r), paint);
                } else {
                    paint.setColor(down[b] ? 0xCC33AAFF : 0x66FFFFFF);
                    canvas.drawCircle(x, y, r, paint);
                    paint.setColor(Color.WHITE);
                    paint.setTextSize(r * .45f);
                    canvas.drawText(names[b], x, y + r * .16f, paint);
                }
            }
            float sx = w * .14f, sy = h * .78f, sr = h * .13f;
            if (stickIcon != null) {
                paint.setColor(0xAAFFFFFF);
                canvas.drawBitmap(stickIcon, null, new RectF(sx - sr, sy - sr, sx + sr, sy + sr),
                        paint);
            } else {
                paint.setColor(0x33FFFFFF);
                canvas.drawCircle(sx, sy, sr, paint);
            }
            paint.setColor(0x99FFFFFF);
            canvas.drawCircle(sx + stickX * h * .095f, sy + stickY * h * .095f, h * .055f, paint);
            if (showFps) {
                paint.setColor(0xAAFFFFFF);
                paint.setTextSize(h * .032f);
                paint.setTextAlign(Paint.Align.LEFT);
                canvas.drawText("FPS " + fps, h * .02f, h * .035f, paint);
                paint.setTextAlign(Paint.Align.CENTER);
            }
            paint.setColor(Color.WHITE);
            paint.setTextSize(h * .035f);
            canvas.drawText(status, w / 2, h * .06f, paint);
        }
    }
}
