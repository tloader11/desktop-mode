// SPDX-License-Identifier: Apache-2.0
/*
 * dri3-probe: what does the X server hand out for a pixmap via DRI3?
 *
 * Mesa's GPU drivers implement texture-from-pixmap by asking the X server for the pixmap's
 * buffer (DRI3 BuffersFromPixmap / BufferFromPixmap) and importing the returned fd as a GPU
 * image. This prints exactly what Termux:X11 returns: fd type (dma-buf, memfd, ashmem...),
 * size, stride, offset, modifier, and whether the fd can be mmap'ed and holds the pixmap's
 * pixels.
 *
 * Build: gcc -O1 -o dri3-probe dri3-probe.c -lxcb -lxcb-dri3 -lX11 -lX11-xcb
 */
#include <X11/Xlib.h>
#include <X11/Xlib-xcb.h>
#include <xcb/xcb.h>
#include <xcb/dri3.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <sys/mman.h>
#include <sys/stat.h>

static void describe_fd(int fd, unsigned stride, unsigned offset, int w, int h) {
    char link[256] = {0}, path[64];
    snprintf(path, sizeof path, "/proc/self/fd/%d", fd);
    ssize_t n = readlink(path, link, sizeof link - 1);
    if (n < 0) strcpy(link, "?");
    off_t size = lseek(fd, 0, SEEK_END);
    lseek(fd, 0, SEEK_SET);
    struct stat st;
    fstat(fd, &st);
    printf("    fd %d -> %s | size %lld | st_mode %o | stride %u offset %u\n",
           fd, link, (long long)size, st.st_mode & 0170000, stride, offset);
    if (size <= 0) size = (off_t)stride * h + offset;
    void *p = mmap(NULL, size, PROT_READ, MAP_SHARED, fd, 0);
    if (p == MAP_FAILED) {
        perror("    mmap");
        return;
    }
    const unsigned char *px = (const unsigned char *)p + offset + (h / 2) * stride + (w / 2) * 4;
    printf("    mmap OK; center pixel bytes = %02x %02x %02x %02x (expect red: 00 00 ff xx as BGRA)\n",
           px[0], px[1], px[2], px[3]);
    munmap(p, size);
}

int main(void) {
    Display *dpy = XOpenDisplay(NULL);
    if (!dpy) { fprintf(stderr, "cannot open display\n"); return 1; }
    xcb_connection_t *c = XGetXCBConnection(dpy);
    Window root = DefaultRootWindow(dpy);
    const int W = 64, H = 64;

    xcb_dri3_query_version_reply_t *ver =
        xcb_dri3_query_version_reply(c, xcb_dri3_query_version(c, 1, 4), NULL);
    if (!ver) { printf("DRI3 not available\n"); return 1; }
    printf("DRI3 version %u.%u\n", ver->major_version, ver->minor_version);

    xcb_generic_error_t *err = NULL;
    xcb_dri3_open_reply_t *op = xcb_dri3_open_reply(c, xcb_dri3_open(c, root, 0), &err);
    if (op) {
        int *fds = xcb_dri3_open_reply_fds(c, op);
        char link[256] = {0}, path[64];
        snprintf(path, sizeof path, "/proc/self/fd/%d", fds[0]);
        readlink(path, link, sizeof link - 1);
        printf("DRI3Open -> fd %d (%s)\n", fds[0], link);
    } else {
        printf("DRI3Open failed (error %d)\n", err ? err->error_code : -1);
    }

    int depths[] = {24, 32};
    for (int i = 0; i < 2; i++) {
        int d = depths[i];
        Pixmap pm = XCreatePixmap(dpy, root, W, H, d);
        GC gc = XCreateGC(dpy, pm, 0, NULL);
        XSetForeground(dpy, gc, d == 32 ? 0xffff0000 : 0xff0000);
        XFillRectangle(dpy, pm, gc, 0, 0, W, H);
        XSync(dpy, False);
        printf("pixmap depth %d:\n", d);

        /* DRI3 1.2+: BuffersFromPixmap (what current Mesa uses) */
        err = NULL;
        xcb_dri3_buffers_from_pixmap_reply_t *r =
            xcb_dri3_buffers_from_pixmap_reply(c, xcb_dri3_buffers_from_pixmap(c, pm), &err);
        if (!r) {
            printf("  BuffersFromPixmap: error %d\n", err ? err->error_code : -1);
        } else {
            printf("  BuffersFromPixmap: %u plane(s), %ux%u depth %u bpp %u modifier 0x%016llx\n",
                   r->nfd, r->width, r->height, r->depth, r->bpp, (unsigned long long)r->modifier);
            int *fds = xcb_dri3_buffers_from_pixmap_reply_fds(c, r);
            uint32_t *strides = xcb_dri3_buffers_from_pixmap_strides(r);
            uint32_t *offsets = xcb_dri3_buffers_from_pixmap_offsets(r);
            for (unsigned p = 0; p < r->nfd; p++) describe_fd(fds[p], strides[p], offsets[p], W, H);
        }

        /* DRI3 1.0: BufferFromPixmap */
        err = NULL;
        xcb_dri3_buffer_from_pixmap_reply_t *r1 =
            xcb_dri3_buffer_from_pixmap_reply(c, xcb_dri3_buffer_from_pixmap(c, pm), &err);
        if (!r1) {
            printf("  BufferFromPixmap: error %d\n", err ? err->error_code : -1);
        } else {
            printf("  BufferFromPixmap: size %u, %ux%u stride %u depth %u bpp %u\n",
                   r1->size, r1->width, r1->height, r1->stride, r1->depth, r1->bpp);
            int *fds = xcb_dri3_buffer_from_pixmap_reply_fds(c, r1);
            describe_fd(fds[0], r1->stride, 0, W, H);
        }
        XFreeGC(dpy, gc);
        XFreePixmap(dpy, pm);
    }
    XCloseDisplay(dpy);
    return 0;
}
