import { useCallback, useEffect, useState } from "react";
import { get } from "./api";

/** Loads a resource, and reloads it every `every` milliseconds while the page is open. */
export function useResource<T>(path: string, every?: number) {
  const [data, setData] = useState<T>();
  const [error, setError] = useState<string>();

  const reload = useCallback(async () => {
    try {
      setData(await get<T>(path));
      setError(undefined);
    } catch (e) {
      setError((e as Error).message);
    }
  }, [path]);

  useEffect(() => {
    setData(undefined);
    void reload();
    if (!every) {
      return;
    }
    const timer = setInterval(reload, every);
    return () => clearInterval(timer);
  }, [reload, every]);

  return { data, error, reload };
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
    const changed = () => setRoute(read());
    window.addEventListener("hashchange", changed);
    return () => window.removeEventListener("hashchange", changed);
  }, []);
  return route;
}
