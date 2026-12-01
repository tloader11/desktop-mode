// SPDX-License-Identifier: Apache-2.0
/*
 * tfp-test: does GLX_EXT_texture_from_pixmap work on this X server + GL driver?
 *
 * KWin (X11) composites by binding every window's pixmap as a GL texture. On Termux:X11 with
 * the Adreno driver, window contents stay black. This reproduces that path in isolation:
 *   1. an X pixmap / a Composite-redirected window, filled red with core X drawing
 *   2. glXCreatePixmap + glXBindTexImageEXT (texture from pixmap)
 *   3. draw the texture into an FBO and read one pixel back
 * Expected output: "pixel = ff0000" (red). Black (000000) = TFP gives an empty texture.
 *
 * Build (in the chroot): gcc -O1 -o tfp-test tfp-test.c -lGL -lX11 -lXcomposite
 * Run: DISPLAY=:0 ./tfp-test                 (default driver)
 *      DISPLAY=:0 LIBGL_ALWAYS_SOFTWARE=1 ./tfp-test         (llvmpipe, reference)
 *      DISPLAY=:0 MESA_LOADER_DRIVER_OVERRIDE=kgsl ./tfp-test
 */
#define GL_GLEXT_PROTOTYPES 1
#include <GL/gl.h>
#include <GL/glext.h>
#include <GL/glx.h>
#include <X11/Xlib.h>
#include <X11/Xutil.h>
#include <X11/extensions/Xcomposite.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

static PFNGLXBINDTEXIMAGEEXTPROC bindTex;
static PFNGLXRELEASETEXIMAGEEXTPROC releaseTex;
static int xerr;

static int on_xerror(Display *d, XErrorEvent *e) {
    char buf[128];
    XGetErrorText(d, e->error_code, buf, sizeof buf);
    fprintf(stderr, "  X error: %s (request %d.%d)\n", buf, e->request_code, e->minor_code);
    xerr++;
    return 0;
}

/* fbconfig that can bind a pixmap of this depth as an RGB(A) texture */
static GLXFBConfig pick_config(Display *dpy, int depth, int *rgba) {
    int n = 0;
    int attrs[] = {
        GLX_DRAWABLE_TYPE, GLX_PIXMAP_BIT,
        GLX_X_RENDERABLE, True,
        GLX_DOUBLEBUFFER, False,
        None
    };
    GLXFBConfig *cfgs = glXChooseFBConfig(dpy, DefaultScreen(dpy), attrs, &n);
    for (int i = 0; i < n; i++) {
        XVisualInfo *vi = glXGetVisualFromFBConfig(dpy, cfgs[i]);
        if (!vi) continue;
        int vdepth = vi->depth;
        XFree(vi);
        if (vdepth != depth) continue;
        int b_rgba = 0, b_rgb = 0, targets = 0;
        glXGetFBConfigAttrib(dpy, cfgs[i], GLX_BIND_TO_TEXTURE_RGBA_EXT, &b_rgba);
        glXGetFBConfigAttrib(dpy, cfgs[i], GLX_BIND_TO_TEXTURE_RGB_EXT, &b_rgb);
        glXGetFBConfigAttrib(dpy, cfgs[i], GLX_BIND_TO_TEXTURE_TARGETS_EXT, &targets);
        if (!(targets & GLX_TEXTURE_2D_BIT_EXT)) continue;
        if (depth == 32 && !b_rgba) continue;
        if (depth != 32 && !b_rgb) continue;
        GLXFBConfig c = cfgs[i];
        *rgba = depth == 32;
        XFree(cfgs);
        return c;
    }
    if (cfgs) XFree(cfgs);
    return NULL;
}

/* Binds pixmap pm as a texture, draws it into an FBO, returns the center pixel (0xRRGGBB). */
static long tfp_pixel2(Display *dpy, Pixmap pm, int depth, int w, int h, long *bottom) {
    int rgba = 0;
    GLXFBConfig cfg = pick_config(dpy, depth, &rgba);
    if (!cfg) {
        printf("  no fbconfig binds depth-%d pixmaps as textures\n", depth);
        return -1;
    }
    int pattrs[] = {
        GLX_TEXTURE_TARGET_EXT, GLX_TEXTURE_2D_EXT,
        GLX_TEXTURE_FORMAT_EXT, rgba ? GLX_TEXTURE_FORMAT_RGBA_EXT : GLX_TEXTURE_FORMAT_RGB_EXT,
        None
    };
    GLXPixmap gp = glXCreatePixmap(dpy, cfg, pm, pattrs);
    XSync(dpy, False);

    GLuint tex, fbo, rb;
    glGenTextures(1, &tex);
    glBindTexture(GL_TEXTURE_2D, tex);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
    bindTex(dpy, gp, GLX_FRONT_LEFT_EXT, NULL);
    XSync(dpy, False);

    glGenRenderbuffers(1, &rb);
    glBindRenderbuffer(GL_RENDERBUFFER, rb);
    glRenderbufferStorage(GL_RENDERBUFFER, GL_RGBA8, w, h);
    glGenFramebuffers(1, &fbo);
    glBindFramebuffer(GL_FRAMEBUFFER, fbo);
    glFramebufferRenderbuffer(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_RENDERBUFFER, rb);
    if (glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE) printf("  FBO incomplete\n");

    glViewport(0, 0, w, h);
    glClearColor(0, 0, 1, 1);              /* blue: "nothing was drawn at all" */
    glClear(GL_COLOR_BUFFER_BIT);
    glEnable(GL_TEXTURE_2D);
    glBegin(GL_QUADS);
    glTexCoord2f(0, 0); glVertex2f(-1, -1);
    glTexCoord2f(1, 0); glVertex2f(1, -1);
    glTexCoord2f(1, 1); glVertex2f(1, 1);
    glTexCoord2f(0, 1); glVertex2f(-1, 1);
    glEnd();
    glFinish();

    unsigned char px[4] = {0}, pb[4] = {0};
    /* FBO row h*3/4 = top of the quad = texture t near 1; row h/4 = bottom */
    glReadPixels(w / 2, h * 3 / 4, 1, 1, GL_RGBA, GL_UNSIGNED_BYTE, px);
    glReadPixels(w / 2, h / 4, 1, 1, GL_RGBA, GL_UNSIGNED_BYTE, pb);
    if (bottom) *bottom = (pb[0] << 16) | (pb[1] << 8) | pb[2];
    GLenum err = glGetError();
    if (err) printf("  GL error 0x%x\n", err);

    releaseTex(dpy, gp, GLX_FRONT_LEFT_EXT);
    glBindFramebuffer(GL_FRAMEBUFFER, 0);
    glDeleteFramebuffers(1, &fbo);
    glDeleteRenderbuffers(1, &rb);
    glDeleteTextures(1, &tex);
    glXDestroyPixmap(dpy, gp);
    return (px[0] << 16) | (px[1] << 8) | px[2];
}

static long tfp_pixel(Display *dpy, Pixmap pm, int depth, int w, int h) {
    return tfp_pixel2(dpy, pm, depth, w, h, NULL);
}

/* Same texture, re-bound after a partial redraw (what KWin does with strict binding):
 * pixmap red -> bind -> left half drawn green -> release + bind -> left must be green,
 * right still red. Returns 1 when correct. */
static int tfp_rebind(Display *dpy, Window root) {
    const int w = 64, h = 64;
    int rgba = 0;
    GLXFBConfig cfg = pick_config(dpy, 24, &rgba);
    if (!cfg) return -1;
    Pixmap pm = XCreatePixmap(dpy, root, w, h, 24);
    GC gc = XCreateGC(dpy, pm, 0, NULL);
    XSetForeground(dpy, gc, 0xff0000);
    XFillRectangle(dpy, pm, gc, 0, 0, w, h);
    XSync(dpy, False);
    int pattrs[] = { GLX_TEXTURE_TARGET_EXT, GLX_TEXTURE_2D_EXT,
                     GLX_TEXTURE_FORMAT_EXT, GLX_TEXTURE_FORMAT_RGB_EXT, None };
    GLXPixmap gp = glXCreatePixmap(dpy, cfg, pm, pattrs);
    GLuint tex, fbo, rb;
    glGenTextures(1, &tex);
    glBindTexture(GL_TEXTURE_2D, tex);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
    glGenRenderbuffers(1, &rb);
    glBindRenderbuffer(GL_RENDERBUFFER, rb);
    glRenderbufferStorage(GL_RENDERBUFFER, GL_RGBA8, w, h);
    glGenFramebuffers(1, &fbo);
    glBindFramebuffer(GL_FRAMEBUFFER, fbo);
    glFramebufferRenderbuffer(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_RENDERBUFFER, rb);
    glViewport(0, 0, w, h);
    glEnable(GL_TEXTURE_2D);
    long left = 0, right = 0;
    for (int pass = 0; pass < 2; pass++) {
        if (pass == 1) {
            XSetForeground(dpy, gc, 0x00ff00);
            XFillRectangle(dpy, pm, gc, 0, 0, w / 2, h);
            XSync(dpy, False);
            releaseTex(dpy, gp, GLX_FRONT_LEFT_EXT);
        }
        glBindTexture(GL_TEXTURE_2D, tex);
        bindTex(dpy, gp, GLX_FRONT_LEFT_EXT, NULL);
        glClearColor(0, 0, 1, 1);
        glClear(GL_COLOR_BUFFER_BIT);
        glBegin(GL_QUADS);
        glTexCoord2f(0, 0); glVertex2f(-1, -1);
        glTexCoord2f(1, 0); glVertex2f(1, -1);
        glTexCoord2f(1, 1); glVertex2f(1, 1);
        glTexCoord2f(0, 1); glVertex2f(-1, 1);
        glEnd();
        glFinish();
        unsigned char a[4], b[4];
        glReadPixels(w / 4, h / 2, 1, 1, GL_RGBA, GL_UNSIGNED_BYTE, a);
        glReadPixels(w * 3 / 4, h / 2, 1, 1, GL_RGBA, GL_UNSIGNED_BYTE, b);
        left = (a[0] << 16) | (a[1] << 8) | a[2];
        right = (b[0] << 16) | (b[1] << 8) | b[2];
        printf("rebind pass %d: left = %06lx, right = %06lx\n", pass, left, right);
    }
    releaseTex(dpy, gp, GLX_FRONT_LEFT_EXT);
    glBindFramebuffer(GL_FRAMEBUFFER, 0);
    glDeleteFramebuffers(1, &fbo);
    glDeleteRenderbuffers(1, &rb);
    glDeleteTextures(1, &tex);
    glXDestroyPixmap(dpy, gp);
    XFreeGC(dpy, gc);
    XFreePixmap(dpy, pm);
    return left == 0x00ff00 && right == 0xff0000;
}

static void report(const char *what, long px) {
    if (px < 0) return;
    printf("%-34s pixel = %06lx  %s\n", what, px,
           px == 0xff0000 ? "OK (red)" : px == 0x0000ff ? "nothing drawn (blue)" :
           px == 0 ? "BLACK: texture empty" : "unexpected");
}

int main(void) {
    Display *dpy = XOpenDisplay(NULL);
    if (!dpy) { fprintf(stderr, "cannot open display\n"); return 1; }
    XSetErrorHandler(on_xerror);
    int scr = DefaultScreen(dpy);
    Window root = RootWindow(dpy, scr);
    const int W = 64, H = 64;

    bindTex = (PFNGLXBINDTEXIMAGEEXTPROC)glXGetProcAddress((const GLubyte *)"glXBindTexImageEXT");
    releaseTex = (PFNGLXRELEASETEXIMAGEEXTPROC)glXGetProcAddress((const GLubyte *)"glXReleaseTexImageEXT");
    if (!bindTex || !releaseTex) { printf("no GLX_EXT_texture_from_pixmap\n"); return 1; }

    /* A context made current on a small unmapped window (FBO rendering only). */
    int vattrs[] = { GLX_RGBA, GLX_RED_SIZE, 8, GLX_GREEN_SIZE, 8, GLX_BLUE_SIZE, 8, None };
    XVisualInfo *vi = glXChooseVisual(dpy, scr, vattrs);
    XSetWindowAttributes swa = { .colormap = XCreateColormap(dpy, root, vi->visual, AllocNone) };
    Window glwin = XCreateWindow(dpy, root, 0, 0, W, H, 0, vi->depth, InputOutput, vi->visual, CWColormap, &swa);
    GLXContext ctx = glXCreateContext(dpy, vi, NULL, True);
    glXMakeCurrent(dpy, glwin, ctx);
    printf("renderer: %s | direct: %s\n", glGetString(GL_RENDERER), glXIsDirect(dpy, ctx) ? "yes" : "no");

    /* 1. plain pixmaps, depth 24 and 32, filled red with core X drawing */
    int depths[] = {24, 32};
    for (int i = 0; i < 2; i++) {
        int d = depths[i];
        Pixmap pm = XCreatePixmap(dpy, root, W, H, d);
        GC gc = XCreateGC(dpy, pm, 0, NULL);
        XSetForeground(dpy, gc, d == 32 ? 0xffff0000 : 0xff0000);
        XFillRectangle(dpy, pm, gc, 0, 0, W, H);
        XSync(dpy, False);
        char what[64];
        snprintf(what, sizeof what, "pixmap depth %d (core X fill)", d);
        report(what, tfp_pixel(dpy, pm, d, W, H));
        XFreeGC(dpy, gc);
        XFreePixmap(dpy, pm);
    }

    /* 1b. orientation and odd size: 61x47, top half red, bottom half green */
    {
        const int w2 = 61, h2 = 47;
        Pixmap pm = XCreatePixmap(dpy, root, w2, h2, 24);
        GC gc = XCreateGC(dpy, pm, 0, NULL);
        XSetForeground(dpy, gc, 0xff0000);
        XFillRectangle(dpy, pm, gc, 0, 0, w2, h2 / 2);
        XSetForeground(dpy, gc, 0x00ff00);
        XFillRectangle(dpy, pm, gc, 0, h2 / 2, w2, h2 - h2 / 2);
        XSync(dpy, False);
        long bottom = -1, top = tfp_pixel2(dpy, pm, 24, w2, h2, &bottom);
        int inv = 0;
        int n = 0;
        GLXFBConfig *c = glXGetFBConfigs(dpy, scr, &n);
        if (n) glXGetFBConfigAttrib(dpy, c[0], GLX_Y_INVERTED_EXT, &inv);
        printf("61x47 red-over-green: quad top = %06lx, quad bottom = %06lx (GLX_Y_INVERTED_EXT=%d)\n",
               top, bottom, inv);
        XFreeGC(dpy, gc);
        XFreePixmap(dpy, pm);
    }

    /* 1c. partial redraw, same texture re-bound */
    {
        int r = tfp_rebind(dpy, root);
        if (r >= 0) printf("rebind after partial redraw: %s\n", r ? "OK (left green, right red)" : "WRONG");
    }

    /* 2. what KWin does: a mapped window, redirected with Composite, its window pixmap */
    XSetWindowAttributes wa = { .background_pixel = 0xff0000, .override_redirect = True };
    Window w = XCreateWindow(dpy, root, 0, 0, W, H, 0, CopyFromParent, InputOutput, CopyFromParent,
                             CWBackPixel | CWOverrideRedirect, &wa);
    XCompositeRedirectWindow(dpy, w, CompositeRedirectManual);
    XMapWindow(dpy, w);
    XClearWindow(dpy, w);
    XSync(dpy, False);
    Pixmap wpm = XCompositeNameWindowPixmap(dpy, w);
    XWindowAttributes a;
    XGetWindowAttributes(dpy, w, &a);
    char what[64];
    snprintf(what, sizeof what, "composite window pixmap depth %d", a.depth);
    report(what, tfp_pixel(dpy, wpm, a.depth, W, H));

    printf("X errors: %d\n", xerr);
    glXMakeCurrent(dpy, None, NULL);
    XCloseDisplay(dpy);
    return 0;
}
