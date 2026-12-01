// SPDX-License-Identifier: Apache-2.0
/*
 * libGLX_dmtfp: a glvnd GLX vendor library that wraps Mesa (libGLX_mesa.so.0) and makes
 * GLX_EXT_texture_from_pixmap work on Termux:X11 with the Adreno (kgsl / zink) drivers.
 *
 * Why: Mesa's GPU drivers implement glXBindTexImageEXT through DRI3: they ask the X server for
 * the pixmap's buffer (DRI3 BuffersFromPixmap) and import it as a texture. Termux:X11 supports
 * DRI3 only one way (clients can hand it buffers) and answers BuffersFromPixmap with BadPixmap,
 * so the texture never gets an image: KWin's GPU compositing shows every window black (kgsl:
 * white). llvmpipe works because it copies the pixmap instead (XGetImage).
 *
 * What it does: every GLX call goes to Mesa unchanged, except
 *   glXCreatePixmap / glXDestroyPixmap   remember the X pixmap, its size, texture target and
 *                                        format, and track its changes with a Damage object
 *   glXBindTexImageEXT                   Mesa's bind, then copy what changed since the last
 *                                        bind (XShmGetImage per damaged rectangle) into the
 *                                        texture bound to the target (glTexSubImage2D); the
 *                                        first bind into a texture copies the whole pixmap
 * All X requests of the shim go over its own connection, so the program's own connection and
 * event queue are not touched. Drawing into a Composite-redirected window is reported to its
 * window pixmap's Damage objects, so window pixmaps work too.
 * KWin must re-bind on every damage for updates to show: kwinrc [Compositing]
 * GLStrictBinding=true, GLStrictBindingFollowsDriver=false.
 *
 * Use: install as libGLX_dmtfp.so.0 where the dynamic linker finds it, and start the program
 * with __GLX_VENDOR_LIBRARY_NAME=dmtfp (glvnd then loads this instead of Mesa).
 * DMTFP_DEBUG=1 prints a line per new pixmap and bind statistics every 10 s (stderr).
 * DMTFP_FULL=1 copies the whole pixmap on every bind (no damage tracking), for comparison.
 *
 * Build: gcc -O2 -shared -fPIC -o libGLX_dmtfp.so.0 libGLX_dmtfp.c \
 *            -lX11 -lXext -lXdamage -lXfixes -lGL -ldl
 */
#define GL_GLEXT_PROTOTYPES 1
#include <GL/gl.h>
#include <GL/glext.h>
#include <GL/glx.h>
#include <GL/glxext.h>
#include <X11/Xlib.h>
#include <X11/Xutil.h>
#include <X11/extensions/XShm.h>
#include <X11/extensions/Xdamage.h>
#include <X11/extensions/Xfixes.h>
#include <glvnd/libglxabi.h>
#include <dlfcn.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ipc.h>
#include <sys/shm.h>
#include <time.h>

#define MESA_VENDOR "libGLX_mesa.so.0"
#define MAX_RECTS 16            /* more damaged rectangles than this: copy their bounding box */

/* Mesa's functions, from its own getProcAddress */
static void *(*mesa_getProcAddress)(const GLubyte *);
static GLXPixmap (*mesa_CreatePixmap)(Display *, GLXFBConfig, Pixmap, const int *);
static void (*mesa_DestroyPixmap)(Display *, GLXPixmap);
static void (*mesa_BindTexImage)(Display *, GLXDrawable, int, const int *);
static void (*mesa_ReleaseTexImage)(Display *, GLXDrawable, int);

static int debug, always_full;
static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;   /* guards everything below */

/* ---- the shim's own X connection ---------------------------------------------------------- */

static Display *own;
static int own_failed, have_damage;
static int x_failed;
static int quiet_handler(Display *d, XErrorEvent *e) { (void)d; (void)e; x_failed = 1; return 0; }

static Display *own_display(Display *app) {
    if (own || own_failed) return own;
    own = XOpenDisplay(DisplayString(app));
    if (!own) { own_failed = 1; fprintf(stderr, "dmtfp: cannot open own X connection\n"); return NULL; }
    int ev, err;
    have_damage = XDamageQueryExtension(own, &ev, &err) && XFixesQueryExtension(own, &ev, &err);
    if (!XShmQueryExtension(own)) fprintf(stderr, "dmtfp: no MIT-SHM, using XGetImage\n");
    if (debug) fprintf(stderr, "dmtfp: own connection to %s, damage tracking %s\n",
                       DisplayString(app), have_damage && !always_full ? "on" : "off");
    return own;
}

/* Runs X requests on the own connection with errors silenced; XSync makes sure every error of
 * those requests arrives while the quiet handler is installed (handlers are process-wide). */
#define QUIET_BEGIN int (*old_handler_)(Display *, XErrorEvent *) = XSetErrorHandler(quiet_handler); x_failed = 0
#define QUIET_END XSync(own, False); XSetErrorHandler(old_handler_)

/* ---- GLX pixmap bookkeeping -------------------------------------------------------------- */

struct pix {
    GLXPixmap glx;
    Pixmap x;
    unsigned w, h, depth;
    GLenum target;          /* GL_TEXTURE_2D or GL_TEXTURE_RECTANGLE */
    int rgba;               /* texture format RGBA (else RGB) */
    Damage damage;          /* 0 = no tracking: always copy everything */
    XserverRegion region;
    GLuint filled_tex;      /* texture that holds the whole pixmap (0 = none yet) */
    struct pix *next;
};
static struct pix *pixes;

static struct pix *find_pix(GLXDrawable d) {
    for (struct pix *p = pixes; p; p = p->next)
        if (p->glx == d) return p;
    return NULL;
}

/* ---- shared-memory image for the copies (one per depth, grown as needed) ------------------- */

struct shmimg {
    unsigned w, h;
    XImage *img;
    XShmSegmentInfo seg;
};
static struct shmimg shm_by_depth[2];   /* [0] depth 24, [1] depth 32 */
static int shm_broken;

static XImage *shm_get(unsigned depth, unsigned w, unsigned h) {
    struct shmimg *s = &shm_by_depth[depth == 32];
    if (s->img && s->w >= w && s->h >= h) return s->img;
    if (s->img) {
        XShmDetach(own, &s->seg);
        XSync(own, False);
        s->img->data = NULL;
        XDestroyImage(s->img);
        shmdt(s->seg.shmaddr);
        s->img = NULL;
    }
    unsigned aw = w > s->w ? w + 64 : s->w, ah = h > s->h ? h + 64 : s->h;
    Visual *vis = DefaultVisual(own, DefaultScreen(own));
    XImage *img = XShmCreateImage(own, vis, depth, ZPixmap, NULL, &s->seg, aw, ah);
    if (!img) return NULL;
    s->seg.shmid = shmget(IPC_PRIVATE, (size_t)img->bytes_per_line * ah, IPC_CREAT | 0600);
    if (s->seg.shmid < 0) { XDestroyImage(img); return NULL; }
    s->seg.shmaddr = img->data = shmat(s->seg.shmid, NULL, 0);
    shmctl(s->seg.shmid, IPC_RMID, NULL);   /* freed once both sides detach */
    s->seg.readOnly = False;
    if (s->seg.shmaddr == (char *)-1 || !XShmAttach(own, &s->seg)) {
        if (s->seg.shmaddr != (char *)-1) shmdt(s->seg.shmaddr);
        img->data = NULL;
        XDestroyImage(img);
        return NULL;
    }
    XSync(own, False);
    s->w = aw; s->h = ah; s->img = img;
    return img;
}

/* ---- statistics ------------------------------------------------------------------------- */

static unsigned long n_binds, n_full, n_rects, n_clean, n_fail;
static double copy_ms, upload_ms, mpix;
static double now_ms(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return t.tv_sec * 1e3 + t.tv_nsec / 1e6;
}
static void stats(void) {
    static double last;
    double t = now_ms();
    if (!last) last = t;
    if (t - last < 10000) return;
    fprintf(stderr, "dmtfp: %lu binds in %.0f s: %lu full, %lu partial rects, %lu unchanged, %lu failed;"
            " %.1f Mpixel copied; copy %.2f ms, upload %.2f ms per bind\n",
            n_binds, (t - last) / 1e3, n_full, n_rects, n_clean, n_fail, mpix,
            n_binds ? copy_ms / n_binds : 0, n_binds ? upload_ms / n_binds : 0);
    last = t;
    n_binds = n_full = n_rects = n_clean = n_fail = 0;
    copy_ms = upload_ms = mpix = 0;
}

/* Copies rectangle (x,y,w,h) of the pixmap into the bound texture. full = define the texture. */
static int copy_rect(struct pix *p, int x, int y, int w, int h, int full) {
    if (x < 0) { w += x; x = 0; }
    if (y < 0) { h += y; y = 0; }
    if (x + w > (int)p->w) w = p->w - x;
    if (y + h > (int)p->h) h = p->h - y;
    if (w <= 0 || h <= 0) return 1;

    double t0 = now_ms();
    XImage *img = NULL, *slow = NULL;
    int row_px = w;     /* XShmGetImage packs rows at the requested width (32-bit pixels) */
    QUIET_BEGIN;
    if (!shm_broken) {
        img = shm_get(p->depth, w, h);
        if (!img) shm_broken = 1;
        else {
            int sw = img->width, sh = img->height;
            img->width = w; img->height = h;
            if (!XShmGetImage(own, p->x, img, x, y, AllPlanes)) x_failed = 1;
            img->width = sw; img->height = sh;
        }
    }
    if (shm_broken) {
        slow = img = XGetImage(own, p->x, x, y, w, h, AllPlanes, ZPixmap);
        if (img) row_px = img->bytes_per_line / 4;
    }
    QUIET_END;
    double t1 = now_ms();
    copy_ms += t1 - t0;
    if (!img || x_failed) {
        if (slow) XDestroyImage(slow);
        return 0;
    }
    glPixelStorei(GL_UNPACK_ROW_LENGTH, row_px);
    if (full)
        glTexImage2D(p->target, 0, p->rgba ? GL_RGBA8 : GL_RGB8, w, h, 0, GL_BGRA, GL_UNSIGNED_BYTE, img->data);
    else
        glTexSubImage2D(p->target, 0, x, y, w, h, GL_BGRA, GL_UNSIGNED_BYTE, img->data);
    upload_ms += now_ms() - t1;
    mpix += (double)w * h / 1e6;
    if (slow) XDestroyImage(slow);
    return 1;
}

/* ---- wrapped GLX functions ---------------------------------------------------------------- */

static GLXPixmap my_CreatePixmap(Display *dpy, GLXFBConfig cfg, Pixmap pixmap, const int *attribs) {
    GLXPixmap gp = mesa_CreatePixmap(dpy, cfg, pixmap, attribs);
    if (!gp) return gp;
    struct pix *p = calloc(1, sizeof *p);
    if (!p) return gp;
    p->glx = gp; p->x = pixmap;
    p->target = GL_TEXTURE_2D;
    p->rgba = 1;
    for (const int *a = attribs; a && a[0] != None; a += 2) {
        if (a[0] == GLX_TEXTURE_TARGET_EXT)
            p->target = a[1] == GLX_TEXTURE_RECTANGLE_EXT ? GL_TEXTURE_RECTANGLE : GL_TEXTURE_2D;
        else if (a[0] == GLX_TEXTURE_FORMAT_EXT)
            p->rgba = a[1] == GLX_TEXTURE_FORMAT_RGBA_EXT;
    }
    pthread_mutex_lock(&lock);
    if (own_display(dpy)) {
        QUIET_BEGIN;
        Window root; int x, y; unsigned bw;
        if (!XGetGeometry(own, pixmap, &root, &x, &y, &p->w, &p->h, &bw, &p->depth)) p->w = p->h = 0;
        if (have_damage && !always_full) {
            p->damage = XDamageCreate(own, pixmap, XDamageReportNonEmpty);
            p->region = XFixesCreateRegion(own, NULL, 0);
        }
        QUIET_END;
        if (x_failed && p->damage) p->damage = 0;
    }
    p->next = pixes; pixes = p;
    pthread_mutex_unlock(&lock);
    if (debug) fprintf(stderr, "dmtfp: pixmap 0x%lx %ux%u depth %u %s %s%s\n", pixmap, p->w, p->h,
                       p->depth, p->target == GL_TEXTURE_2D ? "2D" : "RECT", p->rgba ? "RGBA" : "RGB",
                       p->damage ? " (damage tracked)" : "");
    return gp;
}

static void my_DestroyPixmap(Display *dpy, GLXPixmap gp) {
    pthread_mutex_lock(&lock);
    for (struct pix **pp = &pixes; *pp; pp = &(*pp)->next) {
        if ((*pp)->glx != gp) continue;
        struct pix *dead = *pp;
        *pp = dead->next;
        if (own && (dead->damage || dead->region)) {
            /* the Damage object may already be gone with its pixmap: errors are expected */
            QUIET_BEGIN;
            if (dead->damage) XDamageDestroy(own, dead->damage);
            if (dead->region) XFixesDestroyRegion(own, dead->region);
            QUIET_END;
        }
        free(dead);
        break;
    }
    pthread_mutex_unlock(&lock);
    mesa_DestroyPixmap(dpy, gp);
}

static void my_BindTexImage(Display *dpy, GLXDrawable d, int buffer, const int *attribs) {
    mesa_BindTexImage(dpy, d, buffer, attribs);
    pthread_mutex_lock(&lock);
    struct pix *p = find_pix(d);
    if (!p || !p->w || !p->h || !own) { pthread_mutex_unlock(&lock); return; }

    /* Damage events are not needed (the subtract below returns the region); drop them. */
    while (XPending(own)) { XEvent ev; XNextEvent(own, &ev); }

    GLint tex = 0, tw = 0;
    glGetIntegerv(p->target == GL_TEXTURE_2D ? GL_TEXTURE_BINDING_2D : GL_TEXTURE_BINDING_RECTANGLE, &tex);
    glGetTexLevelParameteriv(p->target, 0, GL_TEXTURE_WIDTH, &tw);
    int full = !p->damage || (GLuint)tex != p->filled_tex || tw != (GLint)p->w;

    /* clean unpack state for our uploads */
    GLint pbo = 0, row = 0, align = 0, skipr = 0, skipp = 0;
    glGetIntegerv(GL_PIXEL_UNPACK_BUFFER_BINDING, &pbo);
    glGetIntegerv(GL_UNPACK_ROW_LENGTH, &row);
    glGetIntegerv(GL_UNPACK_ALIGNMENT, &align);
    glGetIntegerv(GL_UNPACK_SKIP_ROWS, &skipr);
    glGetIntegerv(GL_UNPACK_SKIP_PIXELS, &skipp);
    if (pbo) glBindBuffer(GL_PIXEL_UNPACK_BUFFER, 0);
    glPixelStorei(GL_UNPACK_ALIGNMENT, 4);
    glPixelStorei(GL_UNPACK_SKIP_ROWS, 0);
    glPixelStorei(GL_UNPACK_SKIP_PIXELS, 0);

    int ok = 1;
    n_binds++;
    if (full) {
        if (p->damage) {   /* start tracking from this full copy */
            QUIET_BEGIN;
            XDamageSubtract(own, p->damage, None, None);
            QUIET_END;
        }
        ok = copy_rect(p, 0, 0, p->w, p->h, 1);
        if (ok) { p->filled_tex = tex; n_full++; }
    } else {
        int n = 0;
        XRectangle bounds, *rects = NULL;
        QUIET_BEGIN;
        XDamageSubtract(own, p->damage, None, p->region);
        rects = XFixesFetchRegionAndBounds(own, p->region, &n, &bounds);
        QUIET_END;
        if (x_failed) {
            ok = 0;
        } else if (n == 0) {
            n_clean++;
        } else if (n > MAX_RECTS) {
            ok = copy_rect(p, bounds.x, bounds.y, bounds.width, bounds.height, 0);
            n_rects++;
        } else {
            for (int i = 0; i < n && ok; i++) {
                ok = copy_rect(p, rects[i].x, rects[i].y, rects[i].width, rects[i].height, 0);
                n_rects++;
            }
        }
        if (rects) XFree(rects);
        if (!ok) p->filled_tex = 0;    /* contents uncertain: full copy next time */
    }
    if (!ok) n_fail++;

    glPixelStorei(GL_UNPACK_ROW_LENGTH, row);
    glPixelStorei(GL_UNPACK_ALIGNMENT, align);
    glPixelStorei(GL_UNPACK_SKIP_ROWS, skipr);
    glPixelStorei(GL_UNPACK_SKIP_PIXELS, skipp);
    if (pbo) glBindBuffer(GL_PIXEL_UNPACK_BUFFER, pbo);
    if (debug) stats();
    pthread_mutex_unlock(&lock);
}

static void my_ReleaseTexImage(Display *dpy, GLXDrawable d, int buffer) {
    mesa_ReleaseTexImage(dpy, d, buffer);
}

/* ---- glvnd vendor entry ------------------------------------------------------------------- */

static void *my_getProcAddress(const GLubyte *name) {
    const char *n = (const char *)name;
    if (!strcmp(n, "glXCreatePixmap")) return (void *)my_CreatePixmap;
    if (!strcmp(n, "glXDestroyPixmap")) return (void *)my_DestroyPixmap;
    if (!strcmp(n, "glXBindTexImageEXT")) return (void *)my_BindTexImage;
    if (!strcmp(n, "glXReleaseTexImageEXT")) return (void *)my_ReleaseTexImage;
    return mesa_getProcAddress(name);
}

Bool __glx_Main(uint32_t version, const __GLXapiExports *exports, __GLXvendorInfo *vendor,
                __GLXapiImports *imports) {
    debug = getenv("DMTFP_DEBUG") && atoi(getenv("DMTFP_DEBUG"));
    always_full = getenv("DMTFP_FULL") && atoi(getenv("DMTFP_FULL"));
    void *h = dlopen(MESA_VENDOR, RTLD_NOW | RTLD_LOCAL);
    if (!h) {
        fprintf(stderr, "dmtfp: cannot load %s: %s\n", MESA_VENDOR, dlerror());
        return False;
    }
    __PFNGLXMAINPROC mesa_main = (__PFNGLXMAINPROC)dlsym(h, __GLX_MAIN_PROTO_NAME);
    if (!mesa_main || !mesa_main(version, exports, vendor, imports)) {
        fprintf(stderr, "dmtfp: Mesa's %s failed\n", __GLX_MAIN_PROTO_NAME);
        return False;
    }
    mesa_getProcAddress = imports->getProcAddress;
    mesa_CreatePixmap = mesa_getProcAddress((const GLubyte *)"glXCreatePixmap");
    mesa_DestroyPixmap = mesa_getProcAddress((const GLubyte *)"glXDestroyPixmap");
    mesa_BindTexImage = mesa_getProcAddress((const GLubyte *)"glXBindTexImageEXT");
    mesa_ReleaseTexImage = mesa_getProcAddress((const GLubyte *)"glXReleaseTexImageEXT");
    if (!mesa_CreatePixmap || !mesa_DestroyPixmap || !mesa_BindTexImage || !mesa_ReleaseTexImage) {
        fprintf(stderr, "dmtfp: Mesa lacks texture_from_pixmap entry points; passing through\n");
        return True;
    }
    imports->getProcAddress = my_getProcAddress;
    if (debug) fprintf(stderr, "dmtfp: wrapping %s (GLX vendor ABI %u.%u)%s\n", MESA_VENDOR,
                       version >> 16, version & 0xffff, always_full ? ", full copies" : "");
    return True;
}
