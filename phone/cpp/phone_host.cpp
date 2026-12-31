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
#include <utility>
#include <vector>

#include <android/native_window_jni.h>
#include <jni.h>

#include "core_process.h"
#include "gl_frames.h"
#include "log.h"

namespace {

namespace Protocol = Core::Vr::Protocol;

constexpr uint32_t EyeWidth = 960;
constexpr uint32_t EyeHeight = 1080;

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
    float stick_x{};
    // What swipes have turned the view by, and whether it follows the stick.
    float look_yaw{};
    float look_pitch{};
    bool follow{};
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
    // Where on the window the picture goes: left, top, width, height.
    int picture[4]{};
    std::atomic<float> refresh_rate{120.0f};
    std::atomic<bool> gyro_lean{true};
    /// Off: the phone's turning is ignored and the head looks straight ahead.
    std::atomic<bool> gyro{true};
};

App g_app;

/// Draws the left eye where it belongs, and behind it, where it leaves the window bare, the same
/// picture blurred, darkened and stretched over everything.
class Painter {
public:
    bool Create() {
        const char* vertex = R"(#version 300 es
uniform int flip;
out vec2 uv;
void main() {
    vec2 corner = vec2(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2));
    uv = vec2(corner.x, flip != 0 ? 1.0 - corner.y : corner.y);
    gl_Position = vec4(corner * 2.0 - 1.0, 0.0, 1.0);
}
)";
        const char* fragment = R"(#version 300 es
precision highp float;
uniform sampler2D source;
uniform vec2 scale;
uniform vec2 spread;
uniform float limit_x;
uniform float brightness;
uniform int swap_red_blue;
uniform vec2 texel;
in vec2 uv;
out vec4 color;
vec3 fetch(vec2 at) {
    return texture(source, vec2(min(at.x, limit_x), at.y)).rgb;
}
void main() {
    vec2 at = uv * scale;
    vec3 c;
    if (spread.x > 0.0) {
        c = fetch(at) * 4.0;
        c += 2.0 * (fetch(at + vec2(spread.x, 0.0)) + fetch(at - vec2(spread.x, 0.0)) +
                    fetch(at + vec2(0.0, spread.y)) + fetch(at - vec2(0.0, spread.y)));
        c += fetch(at + spread) + fetch(at - spread) + fetch(at + vec2(spread.x, -spread.y)) +
             fetch(at + vec2(-spread.x, spread.y));
        c /= 16.0;
    } else {
        c = fetch(at);
        if (texel.x > 0.0) {
            // Contrast adaptive sharpening: edges that are sharp already are left alone.
            vec3 n = fetch(at - vec2(0.0, texel.y));
            vec3 s = fetch(at + vec2(0.0, texel.y));
            vec3 w = fetch(at - vec2(texel.x, 0.0));
            vec3 e = fetch(at + vec2(texel.x, 0.0));
            vec3 low = min(c, min(min(n, s), min(w, e)));
            vec3 high = max(c, max(max(n, s), max(w, e)));
            vec3 room = sqrt(clamp(min(low, 1.0 - high) / max(high, vec3(0.001)), 0.0, 1.0));
            vec3 weight = -room / 6.5;
            c = clamp((c + (n + s + w + e) * weight) / (1.0 + 4.0 * weight), 0.0, 1.0);
        }
    }
    if (swap_red_blue != 0) {
        c = c.bgr;
    }
    color = vec4(c * brightness, 1.0);
}
)";
        program = glCreateProgram();
        for (const auto& [type, text] : {std::pair{GL_VERTEX_SHADER, vertex},
                                         std::pair{GL_FRAGMENT_SHADER, fragment}}) {
            const GLuint shader = glCreateShader(type);
            glShaderSource(shader, 1, &text, nullptr);
            glCompileShader(shader);
            glAttachShader(program, shader);
            glDeleteShader(shader);
        }
        glLinkProgram(program);
        GLint linked = GL_FALSE;
        glGetProgramiv(program, GL_LINK_STATUS, &linked);
        if (linked != GL_TRUE) {
            return false;
        }
        glGenVertexArrays(1, &vertex_array);
        glGenTextures(2, textures);
        glGenFramebuffers(2, targets);
        for (int i = 0; i < 2; ++i) {
            glBindTexture(GL_TEXTURE_2D, textures[i]);
            glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, Width[i], Height[i], 0, GL_RGBA,
                         GL_UNSIGNED_BYTE, nullptr);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
            glBindFramebuffer(GL_FRAMEBUFFER, targets[i]);
            glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D,
                                   textures[i], 0);
        }
        glBindFramebuffer(GL_FRAMEBUFFER, 0);
        return true;
    }

    /// `rect` is left, top, width, height on a window of `width` by `height`.
    void Draw(GLuint frame, int width, int height, const int rect[4], bool swap) const {
        glDisable(GL_BLEND);
        glDisable(GL_DEPTH_TEST);
        glDisable(GL_SCISSOR_TEST);
        glUseProgram(program);
        glBindVertexArray(vertex_array);
        glActiveTexture(GL_TEXTURE0);
        // The left eye is the left half of the frame.
        const float edge = 0.5f - 0.5f / (EyeWidth * 2);
        const bool bare = rect[0] > 0 || rect[1] > 0 || rect[2] < width || rect[3] < height;
        if (bare) {
            glBindFramebuffer(GL_FRAMEBUFFER, targets[0]);
            glViewport(0, 0, Width[0], Height[0]);
            Pass(frame, false, 0.5f, 0.5f / Width[0], 1.0f / Height[0], edge, 1.0f, swap);
            glBindFramebuffer(GL_FRAMEBUFFER, targets[1]);
            glViewport(0, 0, Width[1], Height[1]);
            Pass(textures[0], false, 1.0f, 1.0f / Width[1], 1.0f / Height[1], 1.0f, 1.0f, false);
            glBindFramebuffer(GL_FRAMEBUFFER, 0);
            glViewport(0, 0, width, height);
            Pass(textures[1], true, 1.0f, 1.5f / Width[1], 1.5f / Height[1], 1.0f, 0.65f, false);
        }
        glViewport(rect[0], height - rect[1] - rect[3], rect[2], rect[3]);
        Pass(frame, true, 0.5f, 0.0f, 0.0f, edge, 1.0f, swap, true);
    }

private:
    void Pass(GLuint texture, bool flip, float scale_x, float spread_x, float spread_y,
              float limit_x, float brightness, bool swap, bool sharpen = false) const {
        glBindTexture(GL_TEXTURE_2D, texture);
        glUniform1i(glGetUniformLocation(program, "flip"), flip ? 1 : 0);
        glUniform2f(glGetUniformLocation(program, "scale"), scale_x, 1.0f);
        glUniform2f(glGetUniformLocation(program, "spread"), spread_x, spread_y);
        glUniform1f(glGetUniformLocation(program, "limit_x"), limit_x);
        glUniform1f(glGetUniformLocation(program, "brightness"), brightness);
        glUniform1i(glGetUniformLocation(program, "swap_red_blue"), swap ? 1 : 0);
        glUniform2f(glGetUniformLocation(program, "texel"),
                    sharpen ? 1.0f / (EyeWidth * 2) : 0.0f, sharpen ? 1.0f / EyeHeight : 0.0f);
        glDrawArrays(GL_TRIANGLES, 0, 3);
    }

    static constexpr int Width[2] = {240, 60};
    static constexpr int Height[2] = {136, 34};
    GLuint program{};
    GLuint vertex_array{};
    GLuint textures[2]{};
    GLuint targets[2]{};
};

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
    Painter painter;
    if (!frames.Create(gl.display, EyeWidth * 2, EyeHeight, g_app.core) || !painter.Create()) {
        LOGE("unable to set up the frame buffers");
        return;
    }

    float yaw_zero = 0.0f;
    bool have_zero = false;
    float lean = 0.0f;
    float follow_yaw = 0.0f;
    float side = 0.0f;
    int seat_requests = 0;
    bool gyro_was = g_app.gyro;
    uint32_t shown = 0;
    int last_buffer = -1;
    bool swap = false;
    auto next = std::chrono::steady_clock::now();

    // The emulated headset's refreshes, 120 a second, on a thread of their own: showing a
    // picture may wait for the screen, and the game's clock must not.
    std::thread refreshes{[] {
        auto due = std::chrono::steady_clock::now();
        while (!g_app.quit) {
            // 120, 90 or 60 a second: the game is given a frame for every two.
            const float rate = g_app.refresh_rate;
            due += std::chrono::microseconds(static_cast<int>(1000000.0f / rate));
            std::this_thread::sleep_until(due);
            g_app.core.SendRefresh(rate);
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

        // With the gyroscope off the sensor's attitude is left out; swipes and the stick still
        // turn the view. Switching takes "straight ahead" anew.
        const bool gyro = g_app.gyro;
        if (!gyro) {
            input.head = Quat{};
        }
        if (gyro != gyro_was) {
            gyro_was = gyro;
            have_zero = false;
        }
        const float ahead[3] = {0.0f, 0.0f, -1.0f};
        float forward[3];
        Rotate(input.head, ahead, forward);
        if (!have_zero || input.recenter) {
            yaw_zero = std::atan2(-forward[0], -forward[2]);
            have_zero = true;
            seat_requests = 3;
        }
        if (input.recenter) {
            follow_yaw = 0.0f;
        }
        // The view turns the way the stick is held sideways, up to about 45 degrees a second.
        if (input.follow && std::abs(input.stick_x) > 0.25f) {
            const float push = (std::abs(input.stick_x) - 0.25f) / 0.75f;
            follow_yaw -= std::copysign(push, input.stick_x) * 0.8f / 120.0f;
        }
        const float extra = input.look_yaw + follow_yaw;
        const Quat around{0.0f, std::sin(extra / 2), 0.0f, std::cos(extra / 2)};
        const Quat tip{std::sin(input.look_pitch / 2), 0.0f, 0.0f, std::cos(input.look_pitch / 2)};
        const Quat zero{0.0f, std::sin(-yaw_zero / 2), 0.0f, std::cos(-yaw_zero / 2)};
        const Quat head = Mul(Mul(around, Mul(zero, input.head)), tip);
        Rotate(head, ahead, forward);
        const float flat = std::max(0.2f, std::hypot(forward[0], forward[2]));
        lean += ((input.lean ? 0.5f : 0.0f) - lean) * 0.1f;

        Protocol::Pose pose;
        pose.position[0] = forward[0] / flat * lean;
        pose.position[1] = 1.2f;
        pose.position[2] = forward[2] / flat * lean;
        // Tilting the phone past ten degrees moves the head sideways, up to 35 cm at 35.
        const float to_right[3] = {1.0f, 0.0f, 0.0f};
        float axis[3];
        Rotate(Mul(zero, input.head), to_right, axis);
        const float roll = std::asin(std::clamp(axis[1], -1.0f, 1.0f));
        const float beyond = std::abs(roll) - 0.1745f;
        const float wanted =
            g_app.gyro_lean && beyond > 0.0f
                ? -std::copysign(std::min(beyond / 0.436f, 1.0f) * 0.35f, roll)
                : 0.0f;
        side += (wanted - side) * 0.06f;
        const float length = std::max(0.2f, std::hypot(axis[0], axis[2]));
        pose.position[0] += axis[0] / length * side;
        pose.position[2] += axis[2] / length * side;
        pose.orientation[0] = head.x;
        pose.orientation[1] = head.y;
        pose.orientation[2] = head.z;
        pose.orientation[3] = head.w;
        g_app.core.SendOptics(0.063f);
        g_app.core.SendPose(pose);

        // The controller sits below and in front of the eyes and points at what the
        // crosshair shows three metres away.
        const float offset[3] = {-0.032f, -0.16f, -0.35f};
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
        int rect[4]{};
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
            {
                std::scoped_lock lock{g_app.mutex};
                std::copy(g_app.picture, g_app.picture + 4, rect);
            }
            if (rect[2] <= 0 || rect[3] <= 0) {
                rect[0] = rect[1] = 0;
                rect[2] = width;
                rect[3] = height;
            }
            painter.Draw(frames.Texture(last_buffer), width, height, rect, swap);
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
                       jfloat touch_x, jfloat touch_y, jfloat look_yaw,
                       jfloat look_pitch, jboolean follow) {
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
    g_app.input.stick_x = x;
    g_app.input.look_yaw = look_yaw;
    g_app.input.look_pitch = look_pitch;
    g_app.input.follow = follow == JNI_TRUE;
}

JNI(void, nativePicture)(JNIEnv*, jobject, jint x, jint y, jint width, jint height) {
    std::scoped_lock lock{g_app.mutex};
    g_app.picture[0] = x;
    g_app.picture[1] = y;
    g_app.picture[2] = width;
    g_app.picture[3] = height;
}

JNI(void, nativeRefreshRate)(JNIEnv*, jobject, jint rate) {
    g_app.refresh_rate = static_cast<float>(std::clamp<int>(rate, 60, 120));
}

JNI(void, nativeGyro)(JNIEnv*, jobject, jboolean on) {
    g_app.gyro = on == JNI_TRUE;
}

JNI(void, nativeGyroLean)(JNIEnv*, jobject, jboolean on) {
    g_app.gyro_lean = on == JNI_TRUE;
}

JNI(jint, nativePadSpeaker)(JNIEnv*, jobject) {
    return CoreProcess::TakePadSpeakerPeak();
}

/// Motor strength the game asks for, 0 to 255.
JNI(jint, nativeRumble)(JNIEnv*, jobject) {
    const uint64_t feedback = g_app.core.GetPadFeedback();
    return static_cast<jint>(std::max(feedback & 0xff, (feedback >> 8) & 0xff));
}

/// Where the optical axis is in the picture, and the picture's width over its height.
JNI(jfloatArray, nativeView)(JNIEnv* env, jobject) {
    float out[4] = {0.5f, 0.5f, 16.0f / 9.0f, 0.0f};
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
