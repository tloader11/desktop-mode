// SPDX-License-Identifier: GPL-2.0-only
/*
 * gup_retry: turn a transient -ENOMEM from
 * check_and_migrate_movable_pages_or_folios() into -EAGAIN for crosvm vCPU
 * threads, so __gup_longterm_locked() retries the CMA migration instead of
 * failing the long-term pin (which kills the Gunyah/crosvm guest).
 * Bounded per task by max_retries / max_ms. Handler runs in atomic context.
 */
#include <linux/module.h>
#include <linux/kprobes.h>
#include <linux/ptrace.h>
#include <linux/sched.h>
#include <linux/spinlock.h>
#include <linux/ktime.h>
#include <linux/string.h>

#define TARGET_SYM "check_and_migrate_movable_pages_or_folios"
#define NSLOTS 32

static bool enable = true;
module_param(enable, bool, 0644);
static uint max_retries = 1000;
module_param(max_retries, uint, 0644);
static uint max_ms = 500;
module_param(max_ms, uint, 0644);
static ulong rewrites;		/* stats, read-only */
module_param(rewrites, ulong, 0444);
static ulong giveups;
module_param(giveups, ulong, 0444);

struct streak { pid_t pid; u32 count; u64 start_ns; };
static struct streak slots[NSLOTS];	/* pid == 0: free */
static int nactive;			/* number of used slots */
static DEFINE_SPINLOCK(slots_lock);

static struct streak *find_slot(pid_t pid, bool alloc)
{
	struct streak *s, *victim = NULL;

	for (s = slots; s < slots + NSLOTS; s++) {
		if (s->pid == pid)
			return s;
		if (!victim || (victim->pid && (!s->pid || s->start_ns < victim->start_ns)))
			victim = s;	/* prefer a free slot, else the oldest streak */
	}
	if (!alloc)
		return NULL;
	if (!victim->pid)
		nactive++;
	victim->pid = 0;
	return victim;
}

static int ret_handler(struct kretprobe_instance *ri, struct pt_regs *regs)
{
	long ret = (long)regs_return_value(regs);
	pid_t pid = current->pid;
	struct streak *s;
	unsigned long flags;
	bool rewrite = false;
	u64 now;

	if (strncmp(current->comm, "crosvm_vcpu", 11))
		return 0;
	if (ret != -ENOMEM && !READ_ONCE(nactive))
		return 0;	/* fast path: no open streaks */

	spin_lock_irqsave(&slots_lock, flags);
	s = find_slot(pid, ret == -ENOMEM && READ_ONCE(enable));
	if (!s)
		goto out;
	if (ret != -ENOMEM || !READ_ONCE(enable))
		goto release;	/* success / other error ends the streak */

	now = ktime_get_mono_fast_ns();
	if (s->pid != pid) {	/* first failure of a new streak */
		s->pid = pid;
		s->count = 0;
		s->start_ns = now;
	}
	if (s->count < READ_ONCE(max_retries) &&
	    now - s->start_ns < (u64)READ_ONCE(max_ms) * NSEC_PER_MSEC) {
		s->count++;
		rewrites++;
		rewrite = true;
		goto out;
	}
	giveups++;
	pr_warn_ratelimited("gup_retry: giving up for pid %d (%s) after %u retries / %llu ms\n",
			    pid, current->comm, s->count, (now - s->start_ns) / NSEC_PER_MSEC);
release:
	if (s->pid) {
		s->pid = 0;
		nactive--;
	}
out:
	spin_unlock_irqrestore(&slots_lock, flags);
	if (rewrite)
		regs_set_return_value(regs, (unsigned long)-EAGAIN);
	return 0;
}

static struct kretprobe krp = {
	.kp.symbol_name = TARGET_SYM,
	.handler = ret_handler,
	.maxactive = 64,
};

static int __init gup_retry_init(void)
{
	int rc = register_kretprobe(&krp);

	if (rc) {
		pr_err("gup_retry: register_kretprobe(%s) failed: %d\n", TARGET_SYM, rc);
		return rc;
	}
	pr_info("gup_retry: loaded, kretprobe on %s (max_retries=%u max_ms=%u enable=%d)\n",
		TARGET_SYM, max_retries, max_ms, enable);
	return 0;
}

static void __exit gup_retry_exit(void)
{
	unregister_kretprobe(&krp);
	pr_info("gup_retry: unloaded, rewrites=%lu giveups=%lu missed=%d\n",
		rewrites, giveups, krp.nmissed);
}

module_init(gup_retry_init);
module_exit(gup_retry_exit);
MODULE_LICENSE("GPL");
MODULE_DESCRIPTION("Retry transient -ENOMEM from long-term GUP CMA migration for crosvm vCPUs");
