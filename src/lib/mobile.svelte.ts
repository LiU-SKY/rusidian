// Phone layout: the Android app, or any window too narrow for the sidebar
// beside the content. One view at a time, a drawer for the sidebar and a
// bottom bar for the main views (see +page.svelte).

/** The app runs on a phone or tablet (not just a narrow desktop window). */
export const onPhone = typeof navigator !== "undefined" && /Android|iPhone|iPad/i.test(navigator.userAgent);

const NARROW = "(max-width: 640px)";

class Mobile {
  /** Use the phone layout now. */
  on = $state(onPhone);

  constructor() {
    if (typeof window === "undefined" || onPhone) return;
    const mq = window.matchMedia(NARROW);
    this.on = mq.matches;
    mq.addEventListener("change", (e) => (this.on = e.matches));
  }
}

export const mobile = new Mobile();
