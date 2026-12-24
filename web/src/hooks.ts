import { useCallback, useEffect, useRef, useState } from "react";
import { get } from "./api";

/**
 * Loads a resource, and reloads it every `every` milliseconds while the page is open. An empty path loads nothing.
 * An answer to a path no longer asked for is dropped.
 */
export function useResource<T>(path: string, every?: number) {
  const [loaded, setLoaded] = useState<{ path: string; data?: T; error?: string }>({ path });
  const current = useRef(path);
  current.current = path;

  const reload = useCallback(async () => {
    if (!path) {
      return;
    }
    try {
      const data = await get<T>(path);
      if (current.current === path) setLoaded({ path, data });
    } catch (e) {
      if (current.current === path) setLoaded((was) => ({ ...was, path, error: (e as Error).message }));
    }
  }, [path]);

  useEffect(() => {
    void reload();
    if (!every) {
      return;
    }
    const timer = setInterval(reload, every);
    return () => clearInterval(timer);
  }, [reload, every]);

  const fresh = loaded.path === path;
  return { data: fresh ? loaded.data : undefined, error: fresh ? loaded.error : undefined, reload };
}

/** Runs a form's action, keeping the refusal to show beside it. */
export function useAction() {
  const [error, setError] = useState<string>();
  const [busy, setBusy] = useState(false);

  async function run(action: () => Promise<unknown>) {
    setBusy(true);
    setError(undefined);
    try {
      await action();
    } catch (e) {
      setError((e as Error).message);
    } finally {
      setBusy(false);
    }
  }

  return { error, busy, run };
}

export function useRoute() {
  const read = () => window.location.hash.replace(/^#\/?/, "").split("/").filter(Boolean);
  const [route, setRoute] = useState(read);
  useEffect(() => {
    const changed = () => {
      setRoute(read());
      window.scrollTo(0, 0);
    };
    window.addEventListener("hashchange", changed);
    return () => window.removeEventListener("hashchange", changed);
  }, []);
  return route;
}
