import { AwsClient } from "aws4fetch";

export interface Env {
  KV: KVNamespace;
  B2_KEY_ID: string;
  B2_APPLICATION_KEY: string;
  B2_BUCKET_NAME: string;
  B2_ENDPOINT: string;
  B2_REGION: string;
  MAX_OBJECT_BYTES?: string;
  PRESIGN_TTL_SECONDS?: string;
  RATE_LIMIT_PER_MINUTE?: string;
  REGISTER_LIMIT_PER_HOUR?: string;
}

interface DeviceRecord {
  secretHash: string;
  createdAt: number;
}

interface ListedObject {
  key: string;
  size: number;
}

interface ListPage {
  objects: ListedObject[];
  truncated: boolean;
  nextToken: string | null;
}

const SHA256_RE = /^[0-9a-f]{64}$/;
const TOKEN_RE = /^Bearer ([0-9a-f]{32})\.([0-9a-f]{64})$/;
const KEY_RE = /^[0-9a-f]{32}\/[0-9a-f]{64}\.(webp|jpg|png|gif|heic|heif|avif|bmp|tif|dng|bin)$/;
const ALLOWED_EXT = new Set(["webp", "jpg", "png", "gif", "heic", "heif", "avif", "bmp", "tif", "dng", "bin"]);
const DELETE_BATCH = 40; // stays under the Workers free-plan subrequest limit (50)

// ---------------------------------------------------------------- helpers

function json(body: unknown, status = 200, extra: Record<string, string> = {}): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: {
      "content-type": "application/json; charset=utf-8",
      "cache-control": "no-store",
      ...extra,
    },
  });
}

function numberOr(value: string | undefined, fallback: number): number {
  const n = Number(value);
  return Number.isFinite(n) && n > 0 ? n : fallback;
}

function toHex(bytes: Uint8Array): string {
  let out = "";
  for (const b of bytes) out += b.toString(16).padStart(2, "0");
  return out;
}

async function sha256Hex(text: string): Promise<string> {
  const digest = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(text));
  return toHex(new Uint8Array(digest));
}

function randomHex(byteCount: number): string {
  const bytes = new Uint8Array(byteCount);
  crypto.getRandomValues(bytes);
  return toHex(bytes);
}

function timingSafeEqual(a: string, b: string): boolean {
  if (a.length !== b.length) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i++) diff |= a.charCodeAt(i) ^ b.charCodeAt(i);
  return diff === 0;
}

async function readJson(request: Request): Promise<Record<string, unknown> | null> {
  try {
    const body: unknown = await request.json();
    if (body !== null && typeof body === "object" && !Array.isArray(body)) {
      return body as Record<string, unknown>;
    }
    return null;
  } catch {
    return null;
  }
}

// Best-effort, per-isolate limiter. It needs no KV writes (the free KV plan allows
// only 1000 writes/day), so it is not a global limit. See README "Limits".
const hits = new Map<string, { windowStart: number; count: number }>();

function allow(id: string, limitPerMinute: number): boolean {
  const now = Date.now();
  const entry = hits.get(id);
  if (!entry || now - entry.windowStart >= 60_000) {
    if (hits.size > 5000) {
      for (const [k, v] of hits) if (now - v.windowStart >= 60_000) hits.delete(k);
    }
    hits.set(id, { windowStart: now, count: 1 });
    return true;
  }
  if (entry.count >= limitPerMinute) return false;
  entry.count++;
  return true;
}

// ---------------------------------------------------------------- B2 (S3 API)

function s3Client(env: Env): AwsClient {
  return new AwsClient({
    accessKeyId: env.B2_KEY_ID,
    secretAccessKey: env.B2_APPLICATION_KEY,
    service: "s3",
    region: env.B2_REGION,
  });
}

function endpointBase(env: Env): string {
  let endpoint = env.B2_ENDPOINT.trim();
  if (!/^https?:\/\//i.test(endpoint)) endpoint = `https://${endpoint}`;
  return endpoint.replace(/\/+$/, "");
}

function bucketUrl(env: Env): string {
  return `${endpointBase(env)}/${env.B2_BUCKET_NAME}`;
}

function objectUrl(env: Env, key: string): string {
  return `${bucketUrl(env)}/${key}`;
}

async function headObject(
  aws: AwsClient,
  env: Env,
  key: string,
): Promise<{ exists: boolean; size: number }> {
  const res = await aws.fetch(objectUrl(env, key), { method: "HEAD" });
  if (res.status === 404) return { exists: false, size: 0 };
  if (!res.ok) throw new Error(`B2 HEAD failed: ${res.status}`);
  const size = Number(res.headers.get("content-length") ?? "0");
  return { exists: size > 0, size };
}

async function deleteObject(aws: AwsClient, env: Env, key: string): Promise<void> {
  const res = await aws.fetch(objectUrl(env, key), { method: "DELETE" });
  if (!res.ok && res.status !== 404) throw new Error(`B2 DELETE failed: ${res.status}`);
}

async function listObjects(
  aws: AwsClient,
  env: Env,
  prefix: string,
  maxKeys: number,
  token: string | null,
): Promise<ListPage> {
  const url = new URL(bucketUrl(env));
  url.searchParams.set("list-type", "2");
  url.searchParams.set("prefix", prefix);
  url.searchParams.set("max-keys", String(maxKeys));
  if (token) url.searchParams.set("continuation-token", token);
  const res = await aws.fetch(url.toString(), { method: "GET" });
  if (!res.ok) throw new Error(`B2 LIST failed: ${res.status}`);
  const xml = await res.text();
  const objects: ListedObject[] = [];
  for (const m of xml.matchAll(/<Contents>([\s\S]*?)<\/Contents>/g)) {
    const block = m[1];
    const key = /<Key>([\s\S]*?)<\/Key>/.exec(block)?.[1];
    const size = Number(/<Size>(\d+)<\/Size>/.exec(block)?.[1] ?? "0");
    if (key) objects.push({ key, size });
  }
  const truncated = /<IsTruncated>true<\/IsTruncated>/.test(xml);
  const nextToken = /<NextContinuationToken>([\s\S]*?)<\/NextContinuationToken>/.exec(xml)?.[1] ?? null;
  return { objects, truncated, nextToken };
}

// ---------------------------------------------------------------- auth

async function authenticate(request: Request, env: Env): Promise<string | null> {
  const match = TOKEN_RE.exec(request.headers.get("authorization") ?? "");
  if (!match) return null;
  const [, deviceId, secret] = match;
  const record = await env.KV.get<DeviceRecord>(`dev:${deviceId}`, "json");
  if (!record) return null;
  const hash = await sha256Hex(secret);
  return timingSafeEqual(hash, record.secretHash) ? deviceId : null;
}

// ---------------------------------------------------------------- handlers

async function register(request: Request, env: Env): Promise<Response> {
  const ip = request.headers.get("cf-connecting-ip") ?? "unknown";
  const limit = numberOr(env.REGISTER_LIMIT_PER_HOUR, 10);
  const bucket = Math.floor(Date.now() / 3_600_000);
  const counterKey = `reg:${await sha256Hex(ip)}:${bucket}`;
  const used = Number((await env.KV.get(counterKey)) ?? "0");
  if (used >= limit) return json({ error: "rate_limited" }, 429, { "retry-after": "3600" });
  await env.KV.put(counterKey, String(used + 1), { expirationTtl: 7200 });

  const deviceId = randomHex(16);
  const secret = randomHex(32);
  const record: DeviceRecord = { secretHash: await sha256Hex(secret), createdAt: Date.now() };
  await env.KV.put(`dev:${deviceId}`, JSON.stringify(record));
  return json({ deviceId, token: `${deviceId}.${secret}` }, 201);
}

async function presign(request: Request, env: Env, deviceId: string): Promise<Response> {
  const body = await readJson(request);
  if (!body) return json({ error: "invalid_json" }, 400);

  const sha = body.sha256;
  const ext = body.ext;
  const size = body.size;
  const maxBytes = numberOr(env.MAX_OBJECT_BYTES, 200 * 1024 * 1024);

  if (typeof sha !== "string" || !SHA256_RE.test(sha)) return json({ error: "invalid_sha256" }, 400);
  if (typeof ext !== "string" || !ALLOWED_EXT.has(ext)) return json({ error: "invalid_ext" }, 400);
  if (typeof size !== "number" || !Number.isInteger(size) || size <= 0) {
    return json({ error: "invalid_size" }, 400);
  }
  if (size > maxBytes) return json({ error: "too_large", maxBytes }, 413);

  const key = `${deviceId}/${sha}.${ext}`;
  const aws = s3Client(env);

  const existing = await headObject(aws, env, key);
  if (existing.exists) return json({ exists: true, key });

  const ttl = Math.min(numberOr(env.PRESIGN_TTL_SECONDS, 900), 3600);
  const url = new URL(objectUrl(env, key));
  url.searchParams.set("X-Amz-Expires", String(ttl));
  const signed = await aws.sign(url.toString(), { method: "PUT", aws: { signQuery: true } });
  return json({ exists: false, key, url: signed.url, expiresIn: ttl, maxBytes });
}

async function complete(request: Request, env: Env, deviceId: string): Promise<Response> {
  const body = await readJson(request);
  const key = body?.key;
  if (typeof key !== "string" || !KEY_RE.test(key) || !key.startsWith(`${deviceId}/`)) {
    return json({ error: "invalid_key" }, 400);
  }
  const aws = s3Client(env);
  const head = await headObject(aws, env, key);
  if (!head.exists) return json({ error: "not_found" }, 404);

  const maxBytes = numberOr(env.MAX_OBJECT_BYTES, 200 * 1024 * 1024);
  if (head.size > maxBytes) {
    await deleteObject(aws, env, key);
    return json({ error: "too_large", maxBytes }, 413);
  }
  return json({ ok: true, key, size: head.size });
}

async function status(env: Env, deviceId: string): Promise<Response> {
  const aws = s3Client(env);
  let objects = 0;
  let bytes = 0;
  let token: string | null = null;
  let truncated = false;
  for (let page = 0; page < 20; page++) {
    const res: ListPage = await listObjects(aws, env, `${deviceId}/`, 1000, token);
    objects += res.objects.length;
    for (const o of res.objects) bytes += o.size;
    truncated = res.truncated;
    if (!res.truncated || !res.nextToken) {
      truncated = false;
      break;
    }
    token = res.nextToken;
  }
  return json({ deviceId, objects, bytes, partial: truncated });
}

async function deleteData(env: Env, deviceId: string): Promise<Response> {
  const aws = s3Client(env);
  const page = await listObjects(aws, env, `${deviceId}/`, DELETE_BATCH, null);
  await Promise.all(page.objects.map((o) => deleteObject(aws, env, o.key)));
  const done = !page.truncated;
  if (done) await env.KV.delete(`dev:${deviceId}`); // the token stops working once everything is gone
  return json({ deleted: page.objects.length, done });
}

// ---------------------------------------------------------------- router

async function route(request: Request, env: Env): Promise<Response> {
  const url = new URL(request.url);
  const path = url.pathname.replace(/\/+$/, "") || "/";
  const method = request.method.toUpperCase();

  if (path === "/register" && method === "POST") return register(request, env);

  const deviceId = await authenticate(request, env);
  if (!deviceId) return json({ error: "unauthorized" }, 401);

  if (!allow(deviceId, numberOr(env.RATE_LIMIT_PER_MINUTE, 240))) {
    return json({ error: "rate_limited" }, 429, { "retry-after": "30" });
  }

  if (path === "/presign" && method === "POST") return presign(request, env, deviceId);
  if (path === "/complete" && method === "POST") return complete(request, env, deviceId);
  if (path === "/status" && method === "GET") return status(env, deviceId);
  if (path === "/data" && method === "DELETE") return deleteData(env, deviceId);
  return json({ error: "not_found" }, 404);
}

export default {
  async fetch(request: Request, env: Env): Promise<Response> {
    try {
      return await route(request, env);
    } catch (err) {
      console.error("unhandled", err instanceof Error ? err.message : String(err));
      return json({ error: "internal_error" }, 500);
    }
  },
} satisfies ExportedHandler<Env>;
