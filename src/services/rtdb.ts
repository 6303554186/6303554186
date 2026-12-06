import { initializeApp, getApps } from "firebase/app";
import {
  getAuth,
  signInWithEmailAndPassword,
  createUserWithEmailAndPassword,
  signInAnonymously,
  signOut as fbSignOut,
  onAuthStateChanged,
  setPersistence,
  browserLocalPersistence,
} from "firebase/auth";
import {
  getDatabase,
  ref,
  set,
  update,
  onValue,
  get,
  remove,
  push,
  onChildAdded,
  onDisconnect,
  runTransaction,
} from "firebase/database";
import firebaseConfig from "../../firebase-applet-config.json";

const DB_URL = "https://kidguard-3b499-default-rtdb.asia-southeast1.firebasedatabase.app";
const app = getApps().length ? getApps()[0] : initializeApp({ ...firebaseConfig, databaseURL: DB_URL });

export const auth = getAuth(app);
export const db = getDatabase(app, DB_URL);
const persistenceReady = setPersistence(auth, browserLocalPersistence);
export { onAuthStateChanged };

let authenticationPromise: Promise<import("firebase/auth").User> | null = null;
export const ensureAuthenticatedUser = () => {
  if (auth.currentUser) return Promise.resolve(auth.currentUser);
  if (!authenticationPromise) {
    authenticationPromise = persistenceReady.then(() => auth.authStateReady()).then(async () => {
      if (auth.currentUser) return auth.currentUser;
      return (await signInAnonymously(auth)).user;
    }).finally(() => {
      authenticationPromise = null;
    });
  }
  return authenticationPromise;
};

export type StreamMode = "camera" | "audio" | "screen";

export const norm = (code: string) => (code || "").trim().toUpperCase();
export const pathRef = (code: string, sub = "") =>
  ref(db, `devices/${norm(code)}${sub ? `/${sub}` : ""}`);
const streamChannel = (mode: StreamMode) => mode === "screen" ? "screen" : mode === "audio" ? "audio" : "stream";

const clean = (data: any) =>
  JSON.parse(JSON.stringify(data ?? {}, (_, v) => (typeof v === "number" && !Number.isFinite(v) ? 0 : v)));

// ---------------- AUTH ----------------
export const signInWithEmail = (email: string, pass: string) =>
  signInWithEmailAndPassword(auth, email, pass).then((r) => r.user);

export const signUpWithEmail = (email: string, pass: string) =>
  createUserWithEmailAndPassword(auth, email, pass).then((r) => r.user);

export const signOut = () => fbSignOut(auth);

// ---------------- PAIRING & HEARTBEAT ----------------
export const claimCode = async (code: string, parentUid: string) => {
  const c = norm(code);
  const uid = (parentUid || "").trim();
  if (!c || !uid) return null;
  const user = await ensureAuthenticatedUser();
  if (uid !== user.uid) throw new Error("Pairing UID must match the authenticated user.");
  const binding = await runTransaction(pathRef(c, "parentUid"), (existingUid) => {
    if (existingUid == null || existingUid === user.uid) return user.uid;
    return;
  }, { applyLocally: false });
  if (!binding.committed || binding.snapshot.val() !== user.uid) {
    throw new Error("This device is already bound to another parent.");
  }
  const snap = await get(pathRef(c));
  const data = { ...(snap.val() || {}), code: c, parentUid: user.uid, online: true, ts: Date.now() };
  await update(pathRef(c), { code: c, online: true, ts: data.ts });
  return data;
};

export const startHeartbeat = (code: string) => {
  const c = norm(code);
  if (!c) return () => {};
  let cancelled = false;
  let intervalId: number | undefined;
  let onRef: ReturnType<typeof pathRef> | undefined;
  void ensureAuthenticatedUser().then(() => {
    if (cancelled) return;
    const heartbeatRef = pathRef(c, "online");
    onRef = heartbeatRef;
    onDisconnect(heartbeatRef).set(false).catch((error) => console.error("RTDB disconnect setup failed:", error));
    const beat = () => {
      set(heartbeatRef, true).catch((error) => console.error("RTDB heartbeat failed:", error));
      update(pathRef(c), { online: true, ts: Date.now() }).catch((error) => console.error("RTDB heartbeat failed:", error));
    };
    beat();
    intervalId = window.setInterval(beat, 20000);
  }).catch((error) => console.error("Firebase authentication failed before heartbeat:", error));
  return () => {
    cancelled = true;
    if (intervalId !== undefined) window.clearInterval(intervalId);
    if (onRef) set(onRef, false).catch((error) => console.error("RTDB heartbeat cleanup failed:", error));
  };
};

// ---------------- GENERIC PUSH & WATCH ----------------
export const pushData = (code: string, sub: string, data: any) => {
  const c = norm(code);
  if (!c) return Promise.resolve();
  return ensureAuthenticatedUser().then(() => update(pathRef(c, sub), { ...clean(data), ts: Date.now() }));
};

export const watchData = (code: string, sub: string, cb: (val: any) => void) => {
  const c = norm(code);
  if (!c) return () => {};
  let cancelled = false;
  let unsubscribe: (() => void) | undefined;
  void ensureAuthenticatedUser().then(() => {
    if (cancelled) return;
    unsubscribe = onValue(pathRef(c, sub), (snap) => cb(snap.val() ?? null));
  }).catch((error) => console.error("Firebase authentication failed before RTDB subscription:", error));
  return () => {
    cancelled = true;
    unsubscribe?.();
  };
};

export const isDeviceLive = (dev: any, maxAgeMs = 45000) =>
  Boolean(dev?.online && (!dev?.ts || Date.now() - Number(dev.ts) < maxAgeMs));

// ---------------- REMOTE COMMANDS ----------------
export const sendCmd = (code: string, cmd: string, extra: Record<string, any> = {}) =>
  pushData(code, "control", {
    cmd,
    id: `${Date.now()}_${Math.random().toString(36).slice(2, 6)}`,
    ack: false,
    ...extra,
  });

export const watchCmd = (code: string, cb: (cmd: any) => void) => {
  let lastId = "";
  return watchData(code, "control", (c) => {
    if (!c?.cmd || c.ack !== false) return;
    const id = String(c.id || c.ts || `${c.cmd}_${c.requestedAt ?? "default"}`);
    if (id !== lastId) {
      lastId = id;
      cb(c);
    }
  });
};

export const ackCmd = async (code: string) => {
  await ensureAuthenticatedUser();
  return update(pathRef(code, "control"), { ack: true, ackAt: Date.now() });
};

// ---------------- WEBRTC SIGNALING ----------------
export const startStreamNode = async (code: string, mode: StreamMode) => {
  await ensureAuthenticatedUser();
  const now = Date.now();
  return update(pathRef(code, streamChannel(mode)), {
    mode,
    status: "active",
    startedAt: now,
    updatedAt: now,
    offer: null,
    answer: null,
    childCandidates: null,
    parentCandidates: null,
  });
};

export const updateStreamStatus = async (code: string, mode: StreamMode, status: "active" | "stopped" | "error") => {
  await ensureAuthenticatedUser();
  return update(pathRef(code, streamChannel(mode)), {
    status,
    updatedAt: Date.now(),
  });
};

export const sendSDP = async (code: string, mode: StreamMode, type: "offer" | "answer", sdp: RTCSessionDescriptionInit) => {
  await ensureAuthenticatedUser();
  return set(pathRef(code, `${streamChannel(mode)}/${type}`), clean({ type: sdp.type, sdp: sdp.sdp }));
};

export const watchSDP = (
  code: string,
  mode: StreamMode,
  type: "offer" | "answer",
  cb: (sdp: RTCSessionDescriptionInit) => void
) =>
  watchData(code, `${streamChannel(mode)}/${type}`, (val) => {
    if (val?.sdp && val?.type) cb(val);
  });

export const addIce = (
  code: string,
  mode: StreamMode,
  side: "childCandidates" | "parentCandidates",
  candidate: RTCIceCandidateInit
) => {
  const c = norm(code);
  if (!c || !candidate) return Promise.resolve();
  const raw = typeof (candidate as any).toJSON === "function" ? (candidate as any).toJSON() : candidate;
  return ensureAuthenticatedUser().then(() => push(pathRef(c, `${streamChannel(mode)}/${side}`), clean(raw)));
};

export const watchIce = (
  code: string,
  mode: StreamMode,
  side: "childCandidates" | "parentCandidates",
  cb: (candidate: RTCIceCandidateInit) => void
) => {
  const c = norm(code);
  if (!c) return () => {};
  let cancelled = false;
  let unsubscribe: (() => void) | undefined;
  void ensureAuthenticatedUser().then(() => {
    if (cancelled) return;
    unsubscribe = onChildAdded(pathRef(c, `${streamChannel(mode)}/${side}`), (snap) => {
      const val = snap.val();
      if (val) cb(val);
    });
  }).catch((error) => console.error("Firebase authentication failed before ICE subscription:", error));
  return () => {
    cancelled = true;
    unsubscribe?.();
  };
};

export const stopStreamNode = async (code: string, mode: StreamMode = "camera") => {
  await ensureAuthenticatedUser();
  return update(pathRef(code, streamChannel(mode)), {
    status: "stopped",
    updatedAt: Date.now(),
    offer: null,
    answer: null,
    childCandidates: null,
    parentCandidates: null,
  });
};
