// SPDX-License-Identifier: GPL-2.0-or-later
// Phone replacement for the OpenXR host: the gyroscope stands in for the headset, and the left
// eye of every frame is shown on an ordinary window.
#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <condition_variable>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#include <android/hardware_buffer.h>
#include <android/native_window_jni.h>
#include <jni.h>

#include "core_process.h"
#include "gl_frames.h"
#include "log.h"

namespace {

namespace Protocol = Core::Vr::Protocol;

constexpr uint32_t EyeWidth = 1280;
constexpr uint32_t EyeHeight = 720;

/// The emulator draws straight into the shared buffers only when a row in memory is exactly as
/// long as the picture is wide. Gralloc pads some widths (2560 becomes 2816 on Adreno 735), so
/// ask it which of these it leaves alone. The shape on screen comes from the field of view, not
/// from the buffer size. 1920 is known to work and is the last resort.
uint32_t PickBufferWidth() {
    for (const uint32_t width : {EyeWidth * 2, 2816u, 2688u, 2432u, 3072u, 2304u}) {
        AHardwareBuffer_Desc wanted{};
        wanted.width = width;
        wanted.height = EyeHeight;
        wanted.layers = 1;
        wanted.format = AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM;
        // The same usage as in FrameBuffers::Create: the padding depends on it.
        wanted.usage =
            AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE | AHARDWAREBUFFER_USAGE_GPU_FRAMEBUFFER |
            AHARDWAREBUFFER_USAGE_CPU_READ_RARELY | AHARDWAREBUFFER_USAGE_CPU_WRITE_RARELY;
        AHardwareBuffer* buffer = nullptr;
        if (AHardwareBuffer_allocate(&wanted, &buffer) != 0) {
            continue;
        }
        AHardwareBuffer_Desc actual{};
        AHardwareBuffer_describe(buffer, &actual);
        AHardwareBuffer_release(buffer);
        LOGI("buffer width %u gets stride %u", width, actual.stride);
        if (actual.stride == width) {
            return width;
        }
    }
    return 1920;
}

struct Quat {
    float x{}, y{}, z{}, w{1.0f};
};

Quat Mul(const Quat& a, const Quat& b) {
    return {a.w * b.x + a.x * b.w + a.y * b.z - a.z * b.y,
            a.w * b.y - a.x * b.z + a.y * b.w + a.z * b.x,
            a.w * b.z + a.x * b.y - a.y * b.x + a.z * b.w,
            a.w * b.w - a.x * b.x - a.y * b.y - a.z * b.z};
}

void Rotate(const Quat& q, const float in[3], float out[3]) {
    const Quat p{in[0], in[1], in[2], 0.0f};
    const Quat r = Mul(Mul(q, p), {-q.x, -q.y, -q.z, q.w});
    out[0] = r.x;
    out[1] = r.y;
    out[2] = r.z;
}

struct Input {
    Quat head;
    bool lean{};
    bool recenter{};
    float aim_yaw{};
    float aim_pitch{};
};

struct App {
    CoreProcess core;
    std::mutex mutex;
    Input input;
    std::thread render;
    std::atomic<bool> quit{};
    ANativeWindow* window{};
    // Set by the activity, taken over by the render thread.
    ANativeWindow* next_window{};
    bool window_changed{};
    std::condition_variable window_taken;
    std::atomic<uint32_t> frame_count{};
    /// 1 once the picture shown had anything but black in it.
    std::atomic<bool> visible{};
    // Tangents of the shown eye: temple, nose, up, down.
    float fov[4]{};
};

App g_app;

void Render() {
    GlContext gl;
    gl.display = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    eglInitialize(gl.display, nullptr, nullptr);
    const EGLint config_attributes[] = {EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT,
                                        EGL_SURFACE_TYPE,    EGL_WINDOW_BIT | EGL_PBUFFER_BIT,
                                        EGL_RED_SIZE,        8,
                                        EGL_GREEN_SIZE,      8,
                                        EGL_BLUE_SIZE,       8,
                                        EGL_ALPHA_SIZE,      8,
                                        EGL_NONE};
    const EGLint context_attributes[] = {EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE};
    EGLint count = 0;
    eglChooseConfig(gl.display, config_attributes, &gl.config, 1, &count);
    gl.context = eglCreateContext(gl.display, gl.config, EGL_NO_CONTEXT, context_attributes);
    // The frame buffers live as long as this thread: the emulator takes them only once. The
    // window comes and goes underneath them; without one, a tiny off-screen surface stands in.
    const EGLint small[] = {EGL_WIDTH, 1, EGL_HEIGHT, 1, EGL_NONE};
    const EGLSurface offscreen = eglCreatePbufferSurface(gl.display, gl.config, small);
    if (count < 1 || !eglMakeCurrent(gl.display, offscreen, offscreen, gl.context)) {
        LOGE("no OpenGL context: 0x%x", eglGetError());
        return;
    }
    gl.surface = EGL_NO_SURFACE;

    FrameBuffers frames;
    FrameBlitter blitter;
    if (!frames.Create(gl.display, PickBufferWidth(), EyeHeight, g_app.core) || !blitter.Create()) {
        LOGE("unable to set up the frame buffers");
        return;
    }

    float yaw_zero = 0.0f;
    bool have_zero = false;
    float lean = 0.0f;
    int seat_requests = 0;
    uint32_t shown = 0;
    int last_buffer = -1;
    bool swap = false;
    auto next = std::chrono::steady_clock::now();

    // The emulated headset's refreshes, 120 a second, on a thread of their own: showing a
    // picture may wait for the screen, and the game's clock must not.
    std::thread refreshes{[] {
        auto due = std::chrono::steady_clock::now();
        while (!g_app.quit) {
            due += std::chrono::microseconds(8333);
            std::this_thread::sleep_until(due);
            g_app.core.SendRefresh(120.0f);
        }
    }};

    while (!g_app.quit) {
        next += std::chrono::microseconds(8333);
        std::this_thread::sleep_until(next);

        {
            std::scoped_lock lock{g_app.mutex};
            if (g_app.window_changed) {
                eglMakeCurrent(gl.display, offscreen, offscreen, gl.context);
                if (gl.surface != EGL_NO_SURFACE) {
                    if (gl.surface != EGL_NO_SURFACE) {
        eglDestroySurface(gl.display, gl.surface);
    }
    eglDestroySurface(gl.display, offscreen);
                    gl.surface = EGL_NO_SURFACE;
                }
                if (g_app.window != nullptr) {
                    ANativeWindow_release(g_app.window);
                }
                g_app.window = g_app.next_window;
                g_app.next_window = nullptr;
                g_app.window_changed = false;
                if (g_app.window != nullptr) {
                    gl.surface =
                        eglCreateWindowSurface(gl.display, gl.config, g_app.window, nullptr);
                    if (gl.surface == EGL_NO_SURFACE ||
                        !eglMakeCurrent(gl.display, gl.surface, gl.surface, gl.context)) {
                        LOGE("no OpenGL window: 0x%x", eglGetError());
                        gl.surface = EGL_NO_SURFACE;
                        eglMakeCurrent(gl.display, offscreen, offscreen, gl.context);
                    }
                }
                g_app.window_taken.notify_all();
            }
        }

        Input input;
        {
            std::scoped_lock lock{g_app.mutex};
            input = g_app.input;
            g_app.input.recenter = false;
        }

        const float ahead[3] = {0.0f, 0.0f, -1.0f};
        float forward[3];
        Rotate(input.head, ahead, forward);
        if (!have_zero || input.recenter) {
            yaw_zero = std::atan2(-forward[0], -forward[2]);
            have_zero = true;
            seat_requests = 3;
        }
        const Quat zero{0.0f, std::sin(-yaw_zero / 2), 0.0f, std::cos(-yaw_zero / 2)};
        const Quat head = Mul(zero, input.head);
        Rotate(head, ahead, forward);
        const float flat = std::max(0.2f, std::hypot(forward[0], forward[2]));
        lean += ((input.lean ? 0.5f : 0.0f) - lean) * 0.1f;

        Protocol::Pose pose;
        pose.position[0] = forward[0] / flat * lean;
        pose.position[1] = 1.2f;
        pose.position[2] = forward[2] / flat * lean;
        pose.orientation[0] = head.x;
        pose.orientation[1] = head.y;
        pose.orientation[2] = head.z;
        pose.orientation[3] = head.w;
        g_app.core.SendOptics(0.063f);
        g_app.core.SendPose(pose);

        // The controller sits below and in front of the eyes and points at what the
        // crosshair shows three metres away.
        const float offset[3] = {0.0f, -0.07f, -0.35f};
        float placed[3];
        Rotate(head, offset, placed);
        const float tilt = std::atan2(-offset[1], 3.0f + offset[2]) + input.aim_pitch;
        const Quat turn{0.0f, std::sin(input.aim_yaw / 2), 0.0f, std::cos(input.aim_yaw / 2)};
        const Quat raise{std::sin(tilt / 2), 0.0f, 0.0f, std::cos(tilt / 2)};
        const Quat aim = Mul(Mul(head, turn), raise);

        Protocol::PadPose pad;
        pad.flags = Protocol::PadPose::PositionValid | Protocol::PadPose::OrientationValid;
        if (seat_requests > 0) {
            pad.flags |= Protocol::PadPose::RecenterSeat;
            --seat_requests;
        }
        for (int i = 0; i < 3; ++i) {
            pad.position[i] = pose.position[i] + placed[i];
        }
        pad.orientation[0] = aim.x;
        pad.orientation[1] = aim.y;
        pad.orientation[2] = aim.z;
        pad.orientation[3] = aim.w;
        g_app.core.SendPadPose(pad);

        bool fresh = false;
        if (const auto frame = g_app.core.TakeFrame()) {
            if (frames.IsValid(frame->buffer)) {
                last_buffer = static_cast<int>(frame->buffer);
                fresh = true;
                swap = frame->swap_red_blue != 0;
                std::scoped_lock lock{g_app.mutex};
                std::copy(frame->fov, frame->fov + 4, g_app.fov);
                g_app.frame_count = shown + 1;
                if (shown++ == 0) {
                    LOGI("first frame from the game");
                }
            }
        }
        if (fresh && gl.surface != EGL_NO_SURFACE) {
            EGLint width = 0, height = 0;
            eglQuerySurface(gl.display, gl.surface, EGL_WIDTH, &width);
            eglQuerySurface(gl.display, gl.surface, EGL_HEIGHT, &height);
            // Twice as wide as the window: the right eye falls outside of it.
            blitter.Draw(frames.Texture(last_buffer), width * 2, height, swap, false);
            if (shown % 30 == 0 && !g_app.visible) {
                // For finding faults: is there anything but black in the picture?
                uint8_t row[64 * 4]{};
                for (int line = 1; line < 8; ++line) {
                    glReadPixels(width / 2 - 32, height * line / 8, 64, 1, GL_RGBA,
                                 GL_UNSIGNED_BYTE, row);
                    for (int i = 0; i < 64 * 4; ++i) {
                        if (i % 4 != 3 && row[i] > 16) {
                            g_app.visible = true;
                        }
                    }
                }
            }
            eglSwapBuffers(gl.display, gl.surface);
        }
    }

    refreshes.join();
    blitter.Destroy();
    frames.Destroy(gl.display);
    eglMakeCurrent(gl.display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    eglDestroySurface(gl.display, gl.surface);
    eglDestroyContext(gl.display, gl.context);
}

std::string ToString(JNIEnv* env, jstring text) {
    const char* chars = env->GetStringUTFChars(text, nullptr);
    std::string result{chars};
    env->ReleaseStringUTFChars(text, chars);
    return result;
}

/// Hands the render thread another window (or none), and waits until it has let go of the old.
void SetWindow(ANativeWindow* window) {
    if (!g_app.render.joinable()) {
        g_app.render = std::thread{Render};
    }
    std::unique_lock lock{g_app.mutex};
    if (g_app.next_window != nullptr) {
        ANativeWindow_release(g_app.next_window);
    }
    g_app.next_window = window;
    g_app.window_changed = true;
    g_app.window_taken.wait_for(lock, std::chrono::seconds(2),
                                [] { return !g_app.window_changed; });
}

} // namespace

#define JNI(type, name) extern "C" JNIEXPORT type JNICALL \
    Java_com_astrobotquest_vrhost_PhoneActivity_##name

JNI(void, nativeSurface)(JNIEnv* env, jobject, jobject surface) {
    SetWindow(surface != nullptr ? ANativeWindow_fromSurface(env, surface) : nullptr);
}

JNI(void, nativeLogFile)(JNIEnv* env, jobject, jstring path) {
    SetLogFile(ToString(env, path).c_str());
}

/// Frames received from the game, negated while none of them had anything to see.
JNI(jint, nativeFrames)(JNIEnv*, jobject) {
    const int count = static_cast<int>(g_app.frame_count.load());
    return g_app.visible ? count : -count;
}

JNI(jboolean, nativeStartCore)(JNIEnv* env, jobject, jstring loader, jstring runtime,
                               jstring storage, jstring game, jstring log_file,
                               jobjectArray extra_env) {
    CoreLaunch launch;
    launch.loader = ToString(env, loader);
    launch.runtime_root = ToString(env, runtime);
    launch.storage_root = ToString(env, storage);
    launch.game = ToString(env, game);
    launch.log_file = ToString(env, log_file);
    for (jsize i = 0; i < env->GetArrayLength(extra_env); ++i) {
        const auto item = static_cast<jstring>(env->GetObjectArrayElement(extra_env, i));
        const std::string entry = ToString(env, item);
        env->DeleteLocalRef(item);
        const size_t equals = entry.find('=');
        launch.extra_env.emplace_back(entry.substr(0, equals), entry.substr(equals + 1));
    }
    return g_app.core.Start(launch) ? JNI_TRUE : JNI_FALSE;
}

JNI(void, nativeHead)(JNIEnv* env, jobject, jfloatArray quat) {
    float q[4];
    env->GetFloatArrayRegion(quat, 0, 4, q);
    std::scoped_lock lock{g_app.mutex};
    g_app.input.head = {q[0], q[1], q[2], q[3]};
}

JNI(void, nativeInput)(JNIEnv*, jobject, jint buttons, jfloat x, jfloat y, jboolean lean,
                       jboolean recenter, jfloat aim_yaw, jfloat aim_pitch, jboolean touch,
                       jfloat touch_x, jfloat touch_y) {
    PadState pad;
    pad.buttons = static_cast<uint32_t>(buttons);
    pad.left_x = static_cast<uint8_t>(std::clamp(128.0f + x * 127.0f, 0.0f, 255.0f));
    pad.left_y = static_cast<uint8_t>(std::clamp(128.0f + y * 127.0f, 0.0f, 255.0f));
    pad.touch_down = touch == JNI_TRUE;
    pad.touch_x = static_cast<uint16_t>(std::clamp(touch_x, 0.0f, 1.0f) * 1919.0f);
    pad.touch_y = static_cast<uint16_t>(std::clamp(touch_y, 0.0f, 1.0f) * 940.0f);
    g_app.core.SetPad(pad);
    std::scoped_lock lock{g_app.mutex};
    g_app.input.lean = lean == JNI_TRUE;
    g_app.input.recenter |= recenter == JNI_TRUE;
    g_app.input.aim_yaw = aim_yaw;
    g_app.input.aim_pitch = aim_pitch;
}

/// Motor strength the game asks for, 0 to 255.
JNI(jint, nativeRumble)(JNIEnv*, jobject) {
    const uint64_t feedback = g_app.core.GetPadFeedback();
    return static_cast<jint>(std::max(feedback & 0xff, (feedback >> 8) & 0xff));
}

/// Where the optical axis is in the picture, and the picture's width over its height.
JNI(jfloatArray, nativeView)(JNIEnv* env, jobject) {
    float out[4] = {0.5f, 0.5f, static_cast<float>(EyeWidth) / EyeHeight, 0.0f};
    {
        std::scoped_lock lock{g_app.mutex};
        const float* f = g_app.fov;
        if (f[0] > 0 && f[1] > 0 && f[2] > 0 && f[3] > 0) {
            out[0] = f[0] / (f[0] + f[1]);
            out[1] = f[2] / (f[2] + f[3]);
            out[2] = (f[0] + f[1]) / (f[2] + f[3]);
            out[3] = 1.0f; // the game has drawn something
        }
    }
    const jfloatArray result = env->NewFloatArray(4);
    env->SetFloatArrayRegion(result, 0, 4, out);
    return result;
}

JNI(jstring, nativeMessage)(JNIEnv* env, jobject) {
    std::string text;
    const auto state = g_app.core.GetState();
    if (state == CoreProcess::State::Failed || state == CoreProcess::State::Stopped) {
        text = g_app.core.GetMessage();
        if (text.empty()) {
            text = "the emulator stopped";
        }
    }
    return env->NewStringUTF(text.c_str());
}

JNI(void, nativePause)(JNIEnv*, jobject, jboolean paused) {
    g_app.core.SetPaused(paused == JNI_TRUE);
}

JNI(void, nativeStop)(JNIEnv*, jobject) {
    g_app.quit = true;
    if (g_app.render.joinable()) {
        g_app.render.join();
    }
    g_app.core.Stop();
}
