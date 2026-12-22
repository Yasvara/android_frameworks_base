// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Pure Rust EGL 1.4 + OpenGL ES 2.0 FFI, shader pipeline, texture uploader,
//! and quad/font/clock/progress renderer. Zero external crates.

#![allow(non_camel_case_types, non_upper_case_globals, dead_code)]

use std::ffi::{c_char, c_uint, c_void, CStr, CString};
use std::ptr;

use crate::desc_parser::{DYNAMIC_COLOR_COUNT, TEXT_CENTER_VALUE};
use crate::sys::{
    self, BootAnimDisplayC, BootAnimSurfaceHandle, DecodedImage, ANDROID_BITMAP_FORMAT_A_8,
    ANDROID_BITMAP_FORMAT_RGBA_4444, ANDROID_BITMAP_FORMAT_RGBA_8888,
    ANDROID_BITMAP_FORMAT_RGB_565,
};
use crate::{aloge, alogi};

// EGL types & constants
pub type EGLDisplay = *mut c_void;
pub type EGLConfig = *mut c_void;
pub type EGLContext = *mut c_void;
pub type EGLSurface = *mut c_void;
pub type EGLNativeDisplayType = *mut c_void;
pub type EGLNativeWindowType = *mut c_void;
pub type EGLint = i32;
pub type EGLBoolean = c_uint;

pub const EGL_FALSE: EGLBoolean = 0;
pub const EGL_TRUE: EGLBoolean = 1;
pub const EGL_DEFAULT_DISPLAY: EGLNativeDisplayType = ptr::null_mut();
pub const EGL_NO_DISPLAY: EGLDisplay = ptr::null_mut();
pub const EGL_NO_CONTEXT: EGLContext = ptr::null_mut();
pub const EGL_NO_SURFACE: EGLSurface = ptr::null_mut();

pub const EGL_NONE: EGLint = 0x3038;
pub const EGL_RED_SIZE: EGLint = 0x3024;
pub const EGL_GREEN_SIZE: EGLint = 0x3023;
pub const EGL_BLUE_SIZE: EGLint = 0x3022;
pub const EGL_DEPTH_SIZE: EGLint = 0x3025;
pub const EGL_RENDERABLE_TYPE: EGLint = 0x3040;
pub const EGL_OPENGL_ES2_BIT: EGLint = 0x0004;
pub const EGL_CONTEXT_CLIENT_VERSION: EGLint = 0x3098;
pub const EGL_EXTENSIONS: EGLint = 0x3055;
pub const EGL_WIDTH: EGLint = 0x3057;
pub const EGL_HEIGHT: EGLint = 0x3056;
pub const EGL_CONTEXT_PRIORITY_LEVEL_IMG: EGLint = 0x3100;
pub const EGL_CONTEXT_PRIORITY_HIGH_IMG: EGLint = 0x3101;

// OpenGL ES 2.0 types & constants
pub type GLenum = c_uint;
pub type GLboolean = u8;
pub type GLbitfield = c_uint;
pub type GLint = i32;
pub type GLsizei = i32;
pub type GLuint = c_uint;
pub type GLfloat = f32;
pub type GLchar = c_char;

pub const GL_FALSE: GLboolean = 0;
pub const GL_TRIANGLES: GLenum = 0x0004;
pub const GL_SRC_ALPHA: GLenum = 0x0302;
pub const GL_ONE_MINUS_SRC_ALPHA: GLenum = 0x0303;
pub const GL_DITHER: GLenum = 0x0BD0;
pub const GL_BLEND: GLenum = 0x0BE2;
pub const GL_SCISSOR_TEST: GLenum = 0x0C11;
pub const GL_TEXTURE_2D: GLenum = 0x0DE1;
pub const GL_UNSIGNED_BYTE: GLenum = 0x1401;
pub const GL_FLOAT: GLenum = 0x1406;
pub const GL_ALPHA: GLenum = 0x1906;
pub const GL_RGB: GLenum = 0x1907;
pub const GL_RGBA: GLenum = 0x1908;
pub const GL_EXTENSIONS: GLenum = 0x1F03;
pub const GL_NEAREST: GLint = 0x2600;
pub const GL_LINEAR: GLint = 0x2601;
pub const GL_TEXTURE_MAG_FILTER: GLenum = 0x2800;
pub const GL_TEXTURE_MIN_FILTER: GLenum = 0x2801;
pub const GL_TEXTURE_WRAP_S: GLenum = 0x2802;
pub const GL_TEXTURE_WRAP_T: GLenum = 0x2803;
pub const GL_CLAMP_TO_EDGE: GLint = 0x812F;
pub const GL_UNSIGNED_SHORT_4_4_4_4: GLenum = 0x8033;
pub const GL_UNSIGNED_SHORT_5_6_5: GLenum = 0x8363;
pub const GL_TEXTURE0: GLenum = 0x84C0;
pub const GL_FRAGMENT_SHADER: GLenum = 0x8B30;
pub const GL_VERTEX_SHADER: GLenum = 0x8B31;
pub const GL_COMPILE_STATUS: GLenum = 0x8B81;
pub const GL_LINK_STATUS: GLenum = 0x8B82;
pub const GL_INFO_LOG_LENGTH: GLenum = 0x8B84;
pub const GL_COLOR_BUFFER_BIT: GLbitfield = 0x0000_4000;

const FONT_BEGIN_CHAR: u8 = b' ';
const FONT_END_CHAR: u8 = b'~' + 1;
const FONT_NUM_CHARS: usize = (FONT_END_CHAR - FONT_BEGIN_CHAR + 1) as usize;
const FONT_NUM_COLS: usize = 16;
const FONT_NUM_ROWS: usize = FONT_NUM_CHARS / FONT_NUM_COLS;

static QUAD_UVS: [GLfloat; 12] = [
    0.0, 1.0, 1.0, 1.0, 1.0, 0.0, 1.0, 0.0, 0.0, 0.0, 0.0, 1.0,
];

static FULL_SCREEN_QUAD_POSITIONS: [GLfloat; 12] = [
    -1.0, -1.0, 1.0, -1.0, 1.0, 1.0, 1.0, 1.0, -1.0, 1.0, -1.0, -1.0,
];

// Exact GLSL shaders from Android 17 BootAnimationShaders.h
const VERTEX_SHADER_SOURCE: &str = r#"
    precision mediump float;
    attribute vec4 aPosition;
    attribute highp vec2 aUv;
    varying highp vec2 vUv;
    void main() {
        gl_Position = aPosition;
        vUv = aUv;
    }"#;

const IMAGE_FRAG_SHADER_SOURCE: &str = r#"
    precision mediump float;
    uniform sampler2D uTexture;
    uniform float uFade;
    varying highp vec2 vUv;
    void main() {
        vec4 color = texture2D(uTexture, vUv);
        gl_FragColor = vec4(color.x, color.y, color.z, (1.0 - uFade)) * color.a;
    }"#;

const IMAGE_FRAG_BOUNDED_SHADER_SOURCE: &str = r#"
    precision mediump float;
    uniform sampler2D uTexture;
    uniform float uFade;
    uniform vec4 uImageBoundingBox;
    uniform vec2 uDisplaySize;
    varying highp vec2 vUv;
    void main() {
        vec4 color = vec4(0.0);
        vec2 pixelPos = vUv * uDisplaySize;
        if (pixelPos.x >= uImageBoundingBox.x &&
            pixelPos.x <= uImageBoundingBox.x + uImageBoundingBox.z &&
            pixelPos.y >= uImageBoundingBox.y &&
            pixelPos.y <= uImageBoundingBox.y + uImageBoundingBox.w) {
            vec2 localUv = vec2((pixelPos.x - uImageBoundingBox.x) / uImageBoundingBox.z,
                                (pixelPos.y - uImageBoundingBox.y) / uImageBoundingBox.w);
            color = texture2D(uTexture, localUv);
        }
        gl_FragColor = vec4(color.rgb, (1.0 - uFade) * color.a);
    }"#;

const IMAGE_FRAG_DYNAMIC_COLORING_SHADER_SOURCE: &str = r#"
    precision mediump float;
    const float cWhiteMaskThreshold = 0.05;
    uniform sampler2D uTexture;
    uniform float uFade;
    uniform float uColorProgress;
    uniform vec3 uStartColor0;
    uniform vec3 uStartColor1;
    uniform vec3 uStartColor2;
    uniform vec3 uStartColor3;
    uniform vec3 uEndColor0;
    uniform vec3 uEndColor1;
    uniform vec3 uEndColor2;
    uniform vec3 uEndColor3;
    uniform vec4 uImageBoundingBox;
    uniform vec2 uDisplaySize;
    varying highp vec2 vUv;
    void main() {
        vec2 pixelPos = vUv * uDisplaySize;
        if (pixelPos.x >= uImageBoundingBox.x &&
            pixelPos.x <= uImageBoundingBox.x + uImageBoundingBox.z &&
            pixelPos.y >= uImageBoundingBox.y &&
            pixelPos.y <= uImageBoundingBox.y + uImageBoundingBox.w) {
            vec2 localUv = vec2((pixelPos.x - uImageBoundingBox.x) / uImageBoundingBox.z,
                                (pixelPos.y - uImageBoundingBox.y) / uImageBoundingBox.w);
            vec4 mask = texture2D(uTexture, localUv);
            float r = mask.r;
            float g = mask.g;
            float b = mask.b;
            float a = mask.a;
            float useWhiteMask = step(cWhiteMaskThreshold, r)
                * step(cWhiteMaskThreshold, g)
                * step(cWhiteMaskThreshold, b)
                * step(cWhiteMaskThreshold, a);
            vec3 color = r * mix(uStartColor0, uEndColor0, uColorProgress)
                    + g * mix(uStartColor1, uEndColor1, uColorProgress)
                    + b * mix(uStartColor2, uEndColor2, uColorProgress)
                    + a * mix(uStartColor3, uEndColor3, uColorProgress);
            color = mix(color, vec3((r + g + b + a) * 0.25), useWhiteMask);
            gl_FragColor = vec4(color.x, color.y, color.z, (1.0 - uFade));
        } else {
            gl_FragColor = vec4(0.0, 0.0, 0.0, 0.0);
        }
    }"#;

const TEXT_FRAG_SHADER_SOURCE: &str = r#"
    precision mediump float;
    uniform sampler2D uTexture;
    uniform vec4 uCropArea;
    uniform vec4 uImageBoundingBox;
    uniform vec2 uDisplaySize;
    varying highp vec2 vUv;
    void main() {
        vec2 pixelPos = vUv * uDisplaySize;
        if (pixelPos.x >= uImageBoundingBox.x &&
            pixelPos.x <= uImageBoundingBox.x + uImageBoundingBox.z &&
            pixelPos.y >= uImageBoundingBox.y &&
            pixelPos.y <= uImageBoundingBox.y + uImageBoundingBox.w) {
            vec2 localUv = vec2((pixelPos.x - uImageBoundingBox.x) / uImageBoundingBox.z,
                                (pixelPos.y - uImageBoundingBox.y) / uImageBoundingBox.w);
            vec2 uv = vec2(mix(uCropArea.x, uCropArea.z, localUv.x),
                           mix(uCropArea.y, uCropArea.w, localUv.y));
            gl_FragColor = texture2D(uTexture, uv);
        } else {
            gl_FragColor = vec4(0.0);
        }
    }"#;

extern "C" {
    // libEGL
    pub fn eglGetDisplay(display_id: EGLNativeDisplayType) -> EGLDisplay;
    pub fn eglInitialize(dpy: EGLDisplay, major: *mut EGLint, minor: *mut EGLint) -> EGLBoolean;
    pub fn eglChooseConfig(
        dpy: EGLDisplay,
        attrib_list: *const EGLint,
        configs: *mut EGLConfig,
        config_size: EGLint,
        num_config: *mut EGLint,
    ) -> EGLBoolean;
    pub fn eglQueryString(dpy: EGLDisplay, name: EGLint) -> *const c_char;
    pub fn eglCreateContext(
        dpy: EGLDisplay,
        config: EGLConfig,
        share_context: EGLContext,
        attrib_list: *const EGLint,
    ) -> EGLContext;
    pub fn eglCreateWindowSurface(
        dpy: EGLDisplay,
        config: EGLConfig,
        win: EGLNativeWindowType,
        attrib_list: *const EGLint,
    ) -> EGLSurface;
    pub fn eglQuerySurface(
        dpy: EGLDisplay,
        surface: EGLSurface,
        attribute: EGLint,
        value: *mut EGLint,
    ) -> EGLBoolean;
    pub fn eglMakeCurrent(
        dpy: EGLDisplay,
        draw: EGLSurface,
        read: EGLSurface,
        ctx: EGLContext,
    ) -> EGLBoolean;
    pub fn eglSwapBuffers(dpy: EGLDisplay, surface: EGLSurface) -> EGLBoolean;
    pub fn eglDestroySurface(dpy: EGLDisplay, surface: EGLSurface) -> EGLBoolean;
    pub fn eglDestroyContext(dpy: EGLDisplay, ctx: EGLContext) -> EGLBoolean;
    pub fn eglTerminate(dpy: EGLDisplay) -> EGLBoolean;
    pub fn eglReleaseThread() -> EGLBoolean;
    pub fn eglGetError() -> EGLint;

    // libGLESv2
    pub fn glActiveTexture(texture: GLenum);
    pub fn glAttachShader(program: GLuint, shader: GLuint);
    pub fn glBindTexture(target: GLenum, texture: GLuint);
    pub fn glBlendFunc(sfactor: GLenum, dfactor: GLenum);
    pub fn glClear(mask: GLbitfield);
    pub fn glClearColor(red: GLfloat, green: GLfloat, blue: GLfloat, alpha: GLfloat);
    pub fn glCompileShader(shader: GLuint);
    pub fn glCreateProgram() -> GLuint;
    pub fn glCreateShader(shader_type: GLenum) -> GLuint;
    pub fn glDeleteTextures(n: GLsizei, textures: *const GLuint);
    pub fn glDisable(cap: GLenum);
    pub fn glDrawArrays(mode: GLenum, first: GLint, count: GLsizei);
    pub fn glEnable(cap: GLenum);
    pub fn glEnableVertexAttribArray(index: GLuint);
    pub fn glGenTextures(n: GLsizei, textures: *mut GLuint);
    pub fn glGetAttribLocation(program: GLuint, name: *const GLchar) -> GLint;
    pub fn glGetError() -> GLenum;
    pub fn glGetProgramiv(program: GLuint, pname: GLenum, params: *mut GLint);
    pub fn glGetShaderInfoLog(
        shader: GLuint,
        buf_size: GLsizei,
        length: *mut GLsizei,
        info_log: *mut GLchar,
    );
    pub fn glGetShaderiv(shader: GLuint, pname: GLenum, params: *mut GLint);
    pub fn glGetString(name: GLenum) -> *const u8;
    pub fn glGetUniformLocation(program: GLuint, name: *const GLchar) -> GLint;
    pub fn glLinkProgram(program: GLuint);
    pub fn glScissor(x: GLint, y: GLint, width: GLsizei, height: GLsizei);
    pub fn glShaderSource(
        shader: GLuint,
        count: GLsizei,
        string: *const *const GLchar,
        length: *const GLint,
    );
    pub fn glTexImage2D(
        target: GLenum,
        level: GLint,
        internalformat: GLint,
        width: GLsizei,
        height: GLsizei,
        border: GLint,
        format: GLenum,
        ty: GLenum,
        pixels: *const c_void,
    );
    pub fn glTexParameteri(target: GLenum, pname: GLenum, param: GLint);
    pub fn glTexSubImage2D(
        target: GLenum,
        level: GLint,
        xoffset: GLint,
        yoffset: GLint,
        width: GLsizei,
        height: GLsizei,
        format: GLenum,
        ty: GLenum,
        pixels: *const c_void,
    );
    pub fn glUniform1f(location: GLint, v0: GLfloat);
    pub fn glUniform1i(location: GLint, v0: GLint);
    pub fn glUniform2f(location: GLint, v0: GLfloat, v1: GLfloat);
    pub fn glUniform3f(location: GLint, v0: GLfloat, v1: GLfloat, v2: GLfloat);
    pub fn glUniform4f(location: GLint, v0: GLfloat, v1: GLfloat, v2: GLfloat, v3: GLfloat);
    pub fn glUseProgram(program: GLuint);
    pub fn glVertexAttribPointer(
        index: GLuint,
        size: GLint,
        ty: GLenum,
        normalized: GLboolean,
        stride: GLsizei,
        pointer: *const c_void,
    );
    pub fn glViewport(x: GLint, y: GLint, width: GLsizei, height: GLsizei);
}

#[derive(Clone, Copy, Default)]
pub struct Texture {
    pub w: i32,
    pub h: i32,
    pub name: GLuint,
}

#[derive(Clone, Copy, Default)]
pub struct Font {
    pub texture: Texture,
    pub char_width: i32,
    pub char_height: i32,
    pub initialized: bool,
}

pub struct DisplaySurface {
    pub native_window: *mut c_void,
    pub egl_surface: EGLSurface,
    pub width: i32,
    pub height: i32,
    pub display_id: u64,
}

pub struct ShaderLocations {
    pub image_program: GLuint,
    pub image_pos: GLint,
    pub image_uv: GLint,
    pub image_tex: GLint,
    pub image_fade: GLint,
    pub image_bbox: GLint,
    pub image_display_size: GLint,
    pub image_color_progress: GLint,

    pub text_program: GLuint,
    pub text_pos: GLint,
    pub text_uv: GLint,
    pub text_tex: GLint,
    pub text_crop: GLint,
    pub text_bbox: GLint,
    pub text_display_size: GLint,
}

pub struct EglRenderer {
    pub egl_display: EGLDisplay,
    pub egl_config: EGLConfig,
    pub egl_context: EGLContext,
    pub displays: Vec<DisplaySurface>,
    pub shaders: Option<ShaderLocations>,
    pub use_npot: bool,
    quad_positions: [GLfloat; 12],
}

impl Drop for EglRenderer {
    fn drop(&mut self) {
        unsafe {
            if !self.egl_display.is_null() {
                eglMakeCurrent(
                    self.egl_display,
                    EGL_NO_SURFACE,
                    EGL_NO_SURFACE,
                    EGL_NO_CONTEXT,
                );
                if !self.egl_context.is_null() {
                    eglDestroyContext(self.egl_display, self.egl_context);
                }
                for d in &self.displays {
                    if !d.egl_surface.is_null() {
                        eglDestroySurface(self.egl_display, d.egl_surface);
                    }
                }
                eglTerminate(self.egl_display);
            }
            eglReleaseThread();
        }
    }
}

fn choose_egl_config(dpy: EGLDisplay) -> EGLConfig {
    let attribs: [EGLint; 11] = [
        EGL_RENDERABLE_TYPE,
        EGL_OPENGL_ES2_BIT,
        EGL_RED_SIZE,
        8,
        EGL_GREEN_SIZE,
        8,
        EGL_BLUE_SIZE,
        8,
        EGL_DEPTH_SIZE,
        0,
        EGL_NONE,
    ];
    let mut config: EGLConfig = ptr::null_mut();
    let mut num_configs: EGLint = 0;
    unsafe {
        eglChooseConfig(dpy, attribs.as_ptr(), &mut config, 1, &mut num_configs);
    }
    config
}

fn compile_shader(shader_type: GLenum, source: &str) -> GLuint {
    let Ok(c_src) = CString::new(source) else {
        return 0;
    };
    unsafe {
        let shader = glCreateShader(shader_type);
        let src_ptr = c_src.as_ptr();
        glShaderSource(shader, 1, &src_ptr, ptr::null());
        glCompileShader(shader);
        let mut compiled: GLint = 0;
        glGetShaderiv(shader, GL_COMPILE_STATUS, &mut compiled);
        if compiled == 0 {
            let mut max_len: GLint = 0;
            glGetShaderiv(shader, GL_INFO_LOG_LENGTH, &mut max_len);
            if max_len > 0 {
                let mut log = vec![0u8; max_len as usize];
                glGetShaderInfoLog(
                    shader,
                    max_len,
                    &mut max_len,
                    log.as_mut_ptr() as *mut GLchar,
                );
                let msg = String::from_utf8_lossy(&log);
                aloge!("Shader compile failed (type={shader_type}): {msg}");
            }
            return 0;
        }
        shader
    }
}

fn link_program(vert: GLuint, frag: GLuint) -> GLuint {
    unsafe {
        let prog = glCreateProgram();
        glAttachShader(prog, vert);
        glAttachShader(prog, frag);
        glLinkProgram(prog);
        let mut linked: GLint = 0;
        glGetProgramiv(prog, GL_LINK_STATUS, &mut linked);
        if linked == 0 {
            aloge!("Program link failed (vert={vert}, frag={frag})");
            return 0;
        }
        prog
    }
}

#[inline]
fn map_linear(x: f32, a1: f32, a2: f32, b1: f32, b2: f32) -> f32 {
    b1 + (x - a1) * (b2 - b1) / (a2 - a1)
}

#[inline]
fn next_pow2(v: i32) -> i32 {
    if v <= 1 {
        1
    } else {
        (v as u32).next_power_of_two() as i32
    }
}

impl EglRenderer {
    pub fn init(raw_displays: &[BootAnimDisplayC]) -> Option<Self> {
        if raw_displays.is_empty() {
            return None;
        }
        unsafe {
            let dpy = eglGetDisplay(EGL_DEFAULT_DISPLAY);
            if dpy == EGL_NO_DISPLAY || eglInitialize(dpy, ptr::null_mut(), ptr::null_mut()) == EGL_FALSE {
                aloge!("eglInitialize failed");
                return None;
            }
            let config = choose_egl_config(dpy);
            let mut ctx_attribs = vec![EGL_CONTEXT_CLIENT_VERSION, 2];
            let exts_ptr = eglQueryString(dpy, EGL_EXTENSIONS);
            if !exts_ptr.is_null() {
                if let Ok(exts) = CStr::from_ptr(exts_ptr).to_str() {
                    if exts.contains("EGL_IMG_context_priority") {
                        ctx_attribs.push(EGL_CONTEXT_PRIORITY_LEVEL_IMG);
                        ctx_attribs.push(EGL_CONTEXT_PRIORITY_HIGH_IMG);
                    }
                }
            }
            ctx_attribs.push(EGL_NONE);
            let ctx = eglCreateContext(dpy, config, EGL_NO_CONTEXT, ctx_attribs.as_ptr());
            if ctx == EGL_NO_CONTEXT {
                aloge!("eglCreateContext failed");
                eglTerminate(dpy);
                return None;
            }

            let mut displays = Vec::with_capacity(raw_displays.len());
            for raw in raw_displays {
                let surf = eglCreateWindowSurface(dpy, config, raw.native_window, ptr::null());
                if surf == EGL_NO_SURFACE {
                    aloge!("eglCreateWindowSurface failed");
                    return None;
                }
                let mut w: EGLint = raw.width;
                let mut h: EGLint = raw.height;
                eglQuerySurface(dpy, surf, EGL_WIDTH, &mut w);
                eglQuerySurface(dpy, surf, EGL_HEIGHT, &mut h);
                if eglMakeCurrent(dpy, surf, surf, ctx) == EGL_FALSE {
                    aloge!("eglMakeCurrent failed");
                    return None;
                }
                glViewport(0, 0, w, h);
                glScissor(0, 0, w, h);
                displays.push(DisplaySurface {
                    native_window: raw.native_window,
                    egl_surface: surf,
                    width: w,
                    height: h,
                    display_id: raw.display_id,
                });
            }

            let mut use_npot = false;
            let gl_exts_ptr = glGetString(GL_EXTENSIONS);
            if gl_exts_ptr.is_null() {
                glGetError();
            } else if let Ok(exts) = CStr::from_ptr(gl_exts_ptr as *const c_char).to_str() {
                if exts.contains("GL_ARB_texture_non_power_of_two")
                    || exts.contains("GL_OES_texture_npot")
                {
                    use_npot = true;
                }
            }

            Some(Self {
                egl_display: dpy,
                egl_config: config,
                egl_context: ctx,
                displays,
                shaders: None,
                use_npot,
                quad_positions: [
                    -0.5, -0.5, 0.5, -0.5, 0.5, 0.5, 0.5, 0.5, -0.5, 0.5, -0.5, -0.5,
                ],
            })
        }
    }

    pub fn init_shaders(
        &mut self,
        custom_frag: Option<&str>,
        has_animation: bool,
        dynamic_coloring: bool,
        disable_dynamic_coloring: bool,
    ) {
        let frag_src = if disable_dynamic_coloring {
            IMAGE_FRAG_SHADER_SOURCE
        } else if let Some(custom) = custom_frag {
            custom
        } else if dynamic_coloring {
            IMAGE_FRAG_DYNAMIC_COLORING_SHADER_SOURCE
        } else if has_animation {
            IMAGE_FRAG_BOUNDED_SHADER_SOURCE
        } else {
            IMAGE_FRAG_SHADER_SOURCE
        };

        let vert = compile_shader(GL_VERTEX_SHADER, VERTEX_SHADER_SOURCE);
        let img_frag = compile_shader(GL_FRAGMENT_SHADER, frag_src);
        let txt_frag = compile_shader(GL_FRAGMENT_SHADER, TEXT_FRAG_SHADER_SOURCE);

        let image_program = link_program(vert, img_frag);
        let text_program = link_program(vert, txt_frag);

        unsafe {
            let image_pos = glGetAttribLocation(image_program, b"aPosition\0".as_ptr() as *const _);
            let image_uv = glGetAttribLocation(image_program, b"aUv\0".as_ptr() as *const _);
            let image_tex = glGetUniformLocation(image_program, b"uTexture\0".as_ptr() as *const _);
            let image_fade = glGetUniformLocation(image_program, b"uFade\0".as_ptr() as *const _);
            let image_bbox =
                glGetUniformLocation(image_program, b"uImageBoundingBox\0".as_ptr() as *const _);
            let image_display_size =
                glGetUniformLocation(image_program, b"uDisplaySize\0".as_ptr() as *const _);
            let image_color_progress =
                glGetUniformLocation(image_program, b"uColorProgress\0".as_ptr() as *const _);

            if image_pos >= 0 {
                glEnableVertexAttribArray(image_pos as GLuint);
                glVertexAttribPointer(
                    image_pos as GLuint,
                    2,
                    GL_FLOAT,
                    GL_FALSE,
                    0,
                    self.quad_positions.as_ptr() as *const c_void,
                );
            }
            if image_uv >= 0 {
                glEnableVertexAttribArray(image_uv as GLuint);
                glVertexAttribPointer(
                    image_uv as GLuint,
                    2,
                    GL_FLOAT,
                    GL_FALSE,
                    0,
                    QUAD_UVS.as_ptr() as *const c_void,
                );
            }

            let text_pos = glGetAttribLocation(text_program, b"aPosition\0".as_ptr() as *const _);
            let text_uv = glGetAttribLocation(text_program, b"aUv\0".as_ptr() as *const _);
            let text_tex = glGetUniformLocation(text_program, b"uTexture\0".as_ptr() as *const _);
            let text_crop = glGetUniformLocation(text_program, b"uCropArea\0".as_ptr() as *const _);
            let text_bbox =
                glGetUniformLocation(text_program, b"uImageBoundingBox\0".as_ptr() as *const _);
            let text_display_size =
                glGetUniformLocation(text_program, b"uDisplaySize\0".as_ptr() as *const _);

            self.shaders = Some(ShaderLocations {
                image_program,
                image_pos,
                image_uv,
                image_tex,
                image_fade,
                image_bbox,
                image_display_size,
                image_color_progress,
                text_program,
                text_pos,
                text_uv,
                text_tex,
                text_crop,
                text_bbox,
                text_display_size,
            });
        }
    }

    pub fn upload_dynamic_colors(
        &self,
        start_colors: &[[f32; 3]; DYNAMIC_COLOR_COUNT],
        end_colors: &[[f32; 3]; DYNAMIC_COLOR_COUNT],
    ) {
        let Some(s) = &self.shaders else { return };
        unsafe {
            glUseProgram(s.image_program);
            for i in 0..DYNAMIC_COLOR_COUNT {
                let start_name = format!("uStartColor{i}\0");
                let end_name = format!("uEndColor{i}\0");
                let sloc =
                    glGetUniformLocation(s.image_program, start_name.as_ptr() as *const GLchar);
                let eloc =
                    glGetUniformLocation(s.image_program, end_name.as_ptr() as *const GLchar);
                if sloc >= 0 {
                    glUniform3f(sloc, start_colors[i][0], start_colors[i][1], start_colors[i][2]);
                }
                if eloc >= 0 {
                    glUniform3f(eloc, end_colors[i][0], end_colors[i][1], end_colors[i][2]);
                }
            }
        }
    }

    pub fn make_current(&self, idx: usize) -> bool {
        let Some(d) = self.displays.get(idx) else {
            return false;
        };
        unsafe {
            eglMakeCurrent(
                self.egl_display,
                d.egl_surface,
                d.egl_surface,
                self.egl_context,
            ) != EGL_FALSE
        }
    }

    pub fn project_scene(&self, idx: usize) {
        if let Some(d) = self.displays.get(idx) {
            unsafe {
                glViewport(0, 0, d.width, d.height);
                glScissor(0, 0, d.width, d.height);
            }
        }
    }

    pub fn swap_buffers(&self, idx: usize) -> bool {
        let Some(d) = self.displays.get(idx) else {
            return false;
        };
        unsafe { eglSwapBuffers(self.egl_display, d.egl_surface) != EGL_FALSE }
    }

    pub fn resize_display(
        &mut self,
        idx: usize,
        new_w: i32,
        new_h: i32,
        surface_handle: *mut BootAnimSurfaceHandle,
    ) {
        let Some(d) = self.displays.get_mut(idx) else {
            return;
        };
        if d.width == new_w && d.height == new_h {
            return;
        }
        unsafe {
            eglMakeCurrent(
                self.egl_display,
                EGL_NO_SURFACE,
                EGL_NO_SURFACE,
                EGL_NO_CONTEXT,
            );
            eglDestroySurface(self.egl_display, d.egl_surface);
            d.width = new_w;
            d.height = new_h;
            sys::bootanim_surface_resize(surface_handle, idx, new_w, new_h);
            let new_surf = eglCreateWindowSurface(
                self.egl_display,
                self.egl_config,
                d.native_window,
                ptr::null(),
            );
            if eglMakeCurrent(self.egl_display, new_surf, new_surf, self.egl_context) == EGL_FALSE {
                aloge!("resize_display: eglMakeCurrent failed (err={})", eglGetError());
                return;
            }
            d.egl_surface = new_surf;
            glViewport(0, 0, d.width, d.height);
            glScissor(0, 0, d.width, d.height);
            alogi!("Resized display {idx} to {}x{}", d.width, d.height);
        }
    }

    /// Uploads a decoded bitmap into the currently bound `GL_TEXTURE_2D`.
    pub fn upload_decoded_to_bound_texture(&self, img: &DecodedImage, nearest: bool) {
        let w = img.width;
        let h = img.height;
        let tw = next_pow2(w);
        let th = next_pow2(h);
        let need_pot = !self.use_npot && (tw != w || th != h);

        unsafe {
            match img.format {
                ANDROID_BITMAP_FORMAT_RGBA_8888 => {
                    if need_pot {
                        glTexImage2D(
                            GL_TEXTURE_2D, 0, GL_RGBA as GLint, tw, th, 0, GL_RGBA,
                            GL_UNSIGNED_BYTE, ptr::null(),
                        );
                        glTexSubImage2D(
                            GL_TEXTURE_2D, 0, 0, 0, w, h, GL_RGBA, GL_UNSIGNED_BYTE,
                            img.pixels.as_ptr() as *const c_void,
                        );
                    } else {
                        glTexImage2D(
                            GL_TEXTURE_2D, 0, GL_RGBA as GLint, w, h, 0, GL_RGBA,
                            GL_UNSIGNED_BYTE, img.pixels.as_ptr() as *const c_void,
                        );
                    }
                }
                ANDROID_BITMAP_FORMAT_RGB_565 => {
                    if need_pot {
                        glTexImage2D(
                            GL_TEXTURE_2D, 0, GL_RGB as GLint, tw, th, 0, GL_RGB,
                            GL_UNSIGNED_SHORT_5_6_5, ptr::null(),
                        );
                        glTexSubImage2D(
                            GL_TEXTURE_2D, 0, 0, 0, w, h, GL_RGB, GL_UNSIGNED_SHORT_5_6_5,
                            img.pixels.as_ptr() as *const c_void,
                        );
                    } else {
                        glTexImage2D(
                            GL_TEXTURE_2D, 0, GL_RGB as GLint, w, h, 0, GL_RGB,
                            GL_UNSIGNED_SHORT_5_6_5, img.pixels.as_ptr() as *const c_void,
                        );
                    }
                }
                ANDROID_BITMAP_FORMAT_RGBA_4444 => {
                    glTexImage2D(
                        GL_TEXTURE_2D, 0, GL_RGBA as GLint, w, h, 0, GL_RGBA,
                        GL_UNSIGNED_SHORT_4_4_4_4, img.pixels.as_ptr() as *const c_void,
                    );
                }
                ANDROID_BITMAP_FORMAT_A_8 => {
                    glTexImage2D(
                        GL_TEXTURE_2D, 0, GL_ALPHA as GLint, w, h, 0, GL_ALPHA,
                        GL_UNSIGNED_BYTE, img.pixels.as_ptr() as *const c_void,
                    );
                }
                _ => {}
            }

            let filter = if nearest { GL_NEAREST } else { GL_LINEAR };
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, filter);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, filter);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        }
    }

    pub fn create_font_from_bytes(&self, png_bytes: &[u8]) -> Option<Font> {
        let img = sys::decode_image(png_bytes, true, false)?;
        let mut tex_name: GLuint = 0;
        unsafe {
            glGenTextures(1, &mut tex_name);
            glBindTexture(GL_TEXTURE_2D, tex_name);
        }
        self.upload_decoded_to_bound_texture(&img, true);
        Some(Font {
            texture: Texture {
                w: img.width,
                h: img.height,
                name: tex_name,
            },
            char_width: img.width / (FONT_NUM_COLS as i32),
            char_height: img.height / (FONT_NUM_ROWS as i32) / 2,
            initialized: true,
        })
    }

    pub fn draw_textured_quad(
        &mut self,
        x_start: f32,
        y_start: f32,
        width: f32,
        height: f32,
        display_w: i32,
        display_h: i32,
    ) {
        let Some(s) = &self.shaders else { return };
        let x0 = map_linear(x_start, 0.0, display_w as f32, -1.0, 1.0);
        let y0 = map_linear(y_start, 0.0, display_h as f32, -1.0, 1.0);
        let x1 = map_linear(x_start + width, 0.0, display_w as f32, -1.0, 1.0);
        let y1 = map_linear(y_start + height, 0.0, display_h as f32, -1.0, 1.0);
        self.quad_positions = [x0, y0, x1, y0, x1, y1, x1, y1, x0, y1, x0, y0];
        unsafe {
            if s.image_pos >= 0 {
                glEnableVertexAttribArray(s.image_pos as GLuint);
                glVertexAttribPointer(
                    s.image_pos as GLuint,
                    2,
                    GL_FLOAT,
                    GL_FALSE,
                    0,
                    self.quad_positions.as_ptr() as *const c_void,
                );
            }
            if s.image_uv >= 0 {
                glEnableVertexAttribArray(s.image_uv as GLuint);
                glVertexAttribPointer(
                    s.image_uv as GLuint,
                    2,
                    GL_FLOAT,
                    GL_FALSE,
                    0,
                    QUAD_UVS.as_ptr() as *const c_void,
                );
            }
            glDrawArrays(GL_TRIANGLES, 0, 6);
        }
    }

    #[allow(clippy::too_many_arguments)]
    pub fn draw_bounded_frame(
        &self,
        fade: f32,
        color_progress: f32,
        dynamic_coloring: bool,
        anim_w: i32,
        anim_h: i32,
        trim_x: i32,
        trim_y: i32,
        trim_w: i32,
        trim_h: i32,
    ) {
        let Some(s) = &self.shaders else { return };
        unsafe {
            glUseProgram(s.image_program);
            if s.image_tex >= 0 {
                glUniform1i(s.image_tex, 0);
            }
            if s.image_fade >= 0 {
                glUniform1f(s.image_fade, fade);
            }
            if dynamic_coloring && s.image_color_progress >= 0 {
                glUniform1f(s.image_color_progress, color_progress);
            }
            if s.image_display_size >= 0 {
                glUniform2f(s.image_display_size, anim_w as f32, anim_h as f32);
            }
            if s.image_bbox >= 0 {
                glUniform4f(
                    s.image_bbox,
                    trim_x as f32,
                    trim_y as f32,
                    trim_w as f32,
                    trim_h as f32,
                );
            }
            if s.image_pos >= 0 {
                glEnableVertexAttribArray(s.image_pos as GLuint);
                glVertexAttribPointer(
                    s.image_pos as GLuint,
                    2,
                    GL_FLOAT,
                    GL_FALSE,
                    0,
                    FULL_SCREEN_QUAD_POSITIONS.as_ptr() as *const c_void,
                );
            }
            if s.image_uv >= 0 {
                glEnableVertexAttribArray(s.image_uv as GLuint);
                glVertexAttribPointer(
                    s.image_uv as GLuint,
                    2,
                    GL_FLOAT,
                    GL_FALSE,
                    0,
                    QUAD_UVS.as_ptr() as *const c_void,
                );
            }
            glEnable(GL_BLEND);
            glDrawArrays(GL_TRIANGLES, 0, 6);
            glDisable(GL_BLEND);
        }
    }

    pub fn draw_text(
        &self,
        text: &str,
        font: &Font,
        bold: bool,
        x_in: i32,
        y_in: i32,
        display_w: i32,
        display_h: i32,
    ) {
        if !font.initialized || font.char_width <= 0 || font.char_height <= 0 {
            return;
        }
        let Some(s) = &self.shaders else { return };
        let bytes = text.as_bytes();
        let str_w = font.char_width * (bytes.len() as i32);

        let mut x = if x_in == TEXT_CENTER_VALUE {
            (display_w - str_w) / 2
        } else if x_in < 0 {
            display_w + x_in - str_w
        } else {
            x_in
        };
        let y = if y_in == TEXT_CENTER_VALUE {
            (display_h - font.char_height) / 2
        } else if y_in < 0 {
            display_h + y_in - font.char_height
        } else {
            y_in
        };

        unsafe {
            glEnable(GL_BLEND);
            glBindTexture(GL_TEXTURE_2D, font.texture.name);
            glUseProgram(s.text_program);
            if s.text_tex >= 0 {
                glUniform1i(s.text_tex, 0);
            }
            for &raw_c in bytes {
                let c = if (FONT_BEGIN_CHAR..=FONT_END_CHAR).contains(&raw_c) {
                    raw_c
                } else {
                    b'?'
                };
                let char_pos = (c - FONT_BEGIN_CHAR) as usize;
                let row = char_pos / FONT_NUM_COLS;
                let col = char_pos % FONT_NUM_COLS;
                let v0 = (row as f32 + if bold { 0.5 } else { 0.0 }) / (FONT_NUM_ROWS as f32);
                let u0 = (col as f32) / (FONT_NUM_COLS as f32);
                let v1 = v0 + 1.0 / (FONT_NUM_ROWS as f32) / 2.0;
                let u1 = u0 + 1.0 / (FONT_NUM_COLS as f32);

                if s.text_crop >= 0 {
                    glUniform4f(s.text_crop, u0, v0, u1, v1);
                }
                if s.text_display_size >= 0 {
                    glUniform2f(s.text_display_size, display_w as f32, display_h as f32);
                }
                if s.text_bbox >= 0 {
                    glUniform4f(
                        s.text_bbox,
                        x as f32,
                        y as f32,
                        font.char_width as f32,
                        font.char_height as f32,
                    );
                }
                if s.text_pos >= 0 {
                    glEnableVertexAttribArray(s.text_pos as GLuint);
                    glVertexAttribPointer(
                        s.text_pos as GLuint,
                        2,
                        GL_FLOAT,
                        GL_FALSE,
                        0,
                        FULL_SCREEN_QUAD_POSITIONS.as_ptr() as *const c_void,
                    );
                }
                if s.text_uv >= 0 {
                    glEnableVertexAttribArray(s.text_uv as GLuint);
                    glVertexAttribPointer(
                        s.text_uv as GLuint,
                        2,
                        GL_FLOAT,
                        GL_FALSE,
                        0,
                        QUAD_UVS.as_ptr() as *const c_void,
                    );
                }
                glDrawArrays(GL_TRIANGLES, 0, 6);
                x += font.char_width;
            }
            glDisable(GL_BLEND);
            glBindTexture(GL_TEXTURE_2D, 0);
        }
    }

    pub fn draw_clock(
        &self,
        font: &Font,
        x_pos: i32,
        y_pos: i32,
        format_12h: bool,
        display_w: i32,
        display_h: i32,
    ) {
        let now_sec = (sys::realtime_ms() / 1000) as std::ffi::c_long;
        let mut tm = sys::Tm::default();
        unsafe {
            if sys::localtime_r(&now_sec, &mut tm).is_null() {
                return;
            }
        }
        let text = if format_12h {
            let h12 = match tm.tm_hour % 12 {
                0 => 12,
                h => h,
            };
            format!("{h12}:{:02}", tm.tm_min)
        } else {
            format!("{:02}:{:02}", tm.tm_hour, tm.tm_min)
        };
        self.draw_text(&text, font, false, x_pos, y_pos, display_w, display_h);
    }

    pub fn draw_progress(
        &self,
        percent: i32,
        font: &Font,
        x_pos: i32,
        y_pos: i32,
        display_w: i32,
        display_h: i32,
    ) {
        // ';' has ASCII code right after ':', mapped to '%' in progress_font.png.
        let text = format!("{percent};");
        self.draw_text(&text, font, false, x_pos, y_pos, display_w, display_h);
    }
}
