// See https://svelte.dev/docs/kit/types#app.d.ts
declare global {
  namespace App {
    interface PageState {
      /** Phone layout: depth of the back stack when this history entry was pushed. */
      rusidianBack?: number;
    }
  }
}

export {};
