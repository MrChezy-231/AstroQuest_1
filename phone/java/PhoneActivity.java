// SPDX-License-Identifier: GPL-2.0-or-later
package com.astrobotquest.vrhost;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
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
            float aimYaw, float aimPitch, boolean touch, float touchX, float touchY);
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
    // 0: fill the width, 1: half way, 2: the whole picture with black sides.
    private int zoom;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        sensors = (SensorManager) getSystemService(Context.SENSOR_SERVICE);
        vibrator = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
        zoom = getPreferences(MODE_PRIVATE).getInt("zoom16", 2);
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
        root.addView(screen, new FrameLayout.LayoutParams(1, 1, Gravity.CENTER));
        root.addView(overlay);
        setContentView(root);
        handler.post(this::tick);
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        Sensor sensor = sensors.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR);
        if (sensor != null) sensors.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME);
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        nativePause(false);
        if (!Environment.isExternalStorageManager()) {
            status = "Allow access to all files, then come back";
            startActivity(new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.parse("package:" + getPackageName())));
        } else if (!started) {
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
                status = "Put the game folder into AstroMobile/games/CUSA12392, then restart";
                return;
            }
            status = "Installing the emulator...";
            File runtime = new File(getFilesDir(), "runtime");
            RuntimeInstaller.install(this, runtime);
            File config = new File(data, "shadPS4/config.json");
            if (!config.exists()) {
                Files.write(config.toPath(), "{\"Vulkan\":{\"pipeline_cache_enabled\":true}}"
                        .getBytes(StandardCharsets.UTF_8));
            }
            List<String> env = new ArrayList<>();
            env.add("XDG_DATA_HOME=" + data);
            env.add("XDG_CACHE_HOME=" + cache);
            env.add("MESA_SHADER_CACHE_DIR=" + new File(cache, "mesa"));
            env.add("SHADPS4_VR_REFRESH_RATE=120");
            env.add("SHADPS4_VR_PACE=2");
            env.add("SHADPS4_VR_LARGEST_SIZE=3");
            // The view the game draws, as tangents: 106 by 74 degrees, which is 16:9.
            env.add("SHADPS4_VR_FOV_OF=headset");
            env.add("SHADPS4_VR_HEADSET_FOV_TAN=1.3333,1.3333,0.75,0.75");
            env.add("SHADPS4_FRAME_STATS=1");
            // As the original app runs on the headset: no multisampling, and the GPU driver
            // draws straight into its images instead of in tiles. Adreno 735 also gets the
            // driver's depth shortcut (LRZ) and image compression (UBWC) switched off: both
            // can leave black blocks and stripes where the driver gets a new chip wrong.
            env.add("SHADPS4_MAX_MSAA=1");
            env.add("TU_DEBUG=sysmem,nolrz,noubwc");
            env.add("IR3_SHADER_DEBUG=nopreamble");
            status = "Starting the game...";
            File storage = new File(getFilesDir(), "core");
            storage.mkdirs();
            nativeStartCore(getApplicationInfo().nativeLibraryDir + "/libastro_ld.so",
                    runtime.getAbsolutePath(), storage.getAbsolutePath(), eboot.getAbsolutePath(),
                    new File(base, "core.log").getAbsolutePath(), env.toArray(new String[0]));
        } catch (IOException e) {
            status = "Setup failed: " + e.getMessage();
        }
    }

    /** Twenty times a second: picture shape, vibration, errors. */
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
            FrameLayout.LayoutParams p = (FrameLayout.LayoutParams) screen.getLayoutParams();
            if (Math.abs(p.width - width) > 2 || Math.abs(p.height - height) > 2) {
                p.width = width;
                p.height = height;
                screen.setLayoutParams(p);
            }
            overlay.crossX = (root.getWidth() - width) / 2f + width * view[0];
            overlay.crossY = (root.getHeight() - height) / 2f + height * view[1];
        }
        int rumble = nativeRumble();
        if (resumed && rumble > 0) {
            vibrator.vibrate(VibrationEffect.createOneShot(80, Math.min(255, rumble)));
        }
        String message = nativeMessage();
        if (view[3] > 0) status = "";
        overlay.status = message.isEmpty() ? status : message + " (see AstroMobile/core.log)";
        int frames = nativeFrames();
        if (frames < 0) overlay.status = "frames " + -frames + ": picture is still black";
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
    private final class Overlay extends View {
        float crossX, crossY;
        String status = "";
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        // cross, circle, options, lean; places as parts of width and height.
        private final float[][] spots = {
            {.83f, .79f}, {.72f, .64f}, {.93f, .12f}, {.07f, .12f}, {.17f, .12f}, {.91f, .56f}};
        private final String[] names = {"X", "O", "OPT", "LEAN", "ZOOM", "[]"};
        private final Bitmap[] icons = new Bitmap[6];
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
                    | (down[2] ? 0x8 : 0) | (down[5] ? 0x8000 : 0) | (click ? 0x100000 : 0);
            nativeInput(buttons, stickX, stickY, down[3], recentering, aimYaw, aimPitch,
                    touching || click, touchX, touchY);
            recentering = false;
        }

        private float radius(int button) {
            return getHeight() * (button == 0 ? .12f : .08f);
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            int action = e.getActionMasked();
            int index = e.getActionIndex();
            float w = getWidth(), h = getHeight();
            boolean press = action == MotionEvent.ACTION_DOWN
                    || action == MotionEvent.ACTION_POINTER_DOWN;
            boolean release = action == MotionEvent.ACTION_UP
                    || action == MotionEvent.ACTION_POINTER_UP;
            boolean recenter = false;
            int id = e.getPointerId(index);
            if (press) {
                float x = e.getX(index), y = e.getY(index);
                int hit = -1;
                for (int b = 0; b < 6; b++) {
                    if (Math.hypot(x - w * spots[b][0], y - h * spots[b][1]) < radius(b) * 1.2f) {
                        hit = b;
                    }
                }
                if (hit == 2) recenter = true;
                if (hit == 4) {
                    zoom = (zoom + 1) % 3;
                    getPreferences(MODE_PRIVATE).edit().putInt("zoom16", zoom).apply();
                }
                if (recenter) aimYaw = aimPitch = 0;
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
                    stickY = clamp((y - h * .70f) / (h * .13f));
                } else if (pointer == aimId) {
                    // A finger on the free right side turns the controller a little.
                    aimYaw = limit(aimYaw - (x - lastX) / h * .6f);
                    aimPitch = limit(aimPitch - (y - lastY) / h * .6f);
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
            recentering |= recenter;
            send();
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
            paint.setColor(0x33FFFFFF);
            canvas.drawCircle(w * .14f, h * .70f, h * .13f, paint);
            paint.setColor(0x99FFFFFF);
            canvas.drawCircle(w * .14f + stickX * h * .095f, h * .70f + stickY * h * .095f,
                    h * .055f, paint);
            paint.setColor(Color.WHITE);
            paint.setTextSize(h * .035f);
            canvas.drawText(status, w / 2, h * .06f, paint);
        }
    }
}
