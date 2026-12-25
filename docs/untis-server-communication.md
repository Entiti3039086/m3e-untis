# How this app talks to WebUntis

Reverse-engineered, code-verified documentation of every network interaction between
`untis-native` and a WebUntis server. Everything below was read out of this repository
(`src/untis/*.rs`, `src/app.rs`, `src/storage.rs`); paths and line references point at the
implementation, not at official Untis documentation. Where the two disagree, the code wins —
and the disagreeing details are collected in §12.

> Scope: school discovery, login/session, JSON-RPC scraping of master data and timetables,
> the REST token/news endpoints, caching, re-authentication, offline fallback, and the
> persistent artefacts all of that leaves on disk.
>
> Out of scope: the WinUI layer, except where it decides *when* a request is made.

---

## 1. Hosts and surfaces actually used

| # | Surface | Host | Method | Appears in |
|---|---------|------|--------|------------|
| 1 | School directory | `mobile.webuntis.com` | `POST /ms/schoolquery2` (JSON-RPC 2.0, **array** params) | `src/untis/school.rs:29` |
| 2 | Main API | `{server}` from step 1 | `POST /WebUntis/jsonrpc.do?school={loginName}` (JSON-RPC 2.0, **object** params) | `src/untis/client.rs:111` |
| 3 | REST token | `{server}` | `GET /WebUntis/api/token/new` | `src/untis/client.rs:176` |
| 4 | News widget | `{server}` | `GET /WebUntis/api/public/news/newsWidgetData?date=YYYYMMDD` | `src/untis/client.rs:548` |
| 5 | Messages REST (fallback) | `{server}` | `GET /WebUntis/api/rest/view/v1/messages?date=YYYYMMDD` | `src/untis/client.rs:556` |

`{server}` is **always a bare host** (`borys.webuntis.com`), never a URL. Every outgoing request is
built as `https://{server}/…` and the HTTP client is created with `.https_only(true)`
(`client.rs:73`). Consequence: a school whose portal is http-only cannot be used at all, and a
manually typed `http://school.example/foo` login is silently upgraded to https and truncated to
the host (`normalize_host`, `src/untis/models.rs:65`).

The client **User-Agent** is the constant `untis-native/0.1` on all five surfaces
(`client.rs:23`, `school.rs:12`) — the same string is also sent as JSON-RPC `params.client` on
login, which is how the server labels this client in its logs.

Two separate HTTP clients exist:

* `src/untis/school.rs` — one lazy `static` client for discovery: 20 s timeout, 10 s connect,
  **no cookie store** (discovery is unauthenticated and stateless).
* `src/untis/client.rs` — one `reqwest::Client` per signed-in session: `cookie_store(true)`,
  30 s timeout, 15 s connect, `gzip(true)`, `rustls-tls` (no OpenSSL).

---

## 2. School discovery

`src/untis/school.rs:29`

```http
POST https://mobile.webuntis.com/ms/schoolquery2
Content-Type: application/json

{
  "id": "1",
  "jsonrpc": "2.0",
  "method": "searchSchool",
  "params": [ { "search": "example gym" } ]
}
```

Notes that matter:

* `params` is an **array** here — the only place in the whole app that does not use object
  params. Keep it that way; the endpoint is a different service from `jsonrpc.do`.
* `id` is the string `"1"`, always. It is a constant, not a counter (unlike `client.rs`).
* Queries shorter than **2 characters** are answered locally with an empty list; no request is
  made (`school.rs:31`). The UI additionally debounces typing by 450 ms and cancels the previous
  task (`app.rs` `Msg::SchoolQueryChanged` / `RunSchoolSearch`).
* Server-side cap: the endpoint rejects broad searches with a message containing
  `too many`, which is mapped to the dedicated `UntisError::TooManyResults` and rendered as
  "keep typing" (`school.rs:58`).

Response fields consumed (all tolerant, ids may be strings *or* numbers —
`School::from_value`, `models.rs:23`):

```json
{ "result": { "schools": [ {
    "id": 1234567,
    "loginName": "example-gym",          // → ?school= parameter
    "server": "example-gym.webuntis.com", // → host
    "displayName": "Example Gymnasium",
    "address": "12345, Example City, …",
    "schoolId": 1234567                   // kept as a string, display only
} ] } }
```

An entry without `loginName` **or** without `server` is dropped (`models.rs:50`). `serverUrl` is
ignored entirely — the app rebuilds URLs from `server` + `loginName` itself.

---

## 3. Session establishment

`src/untis/client.rs:118` (`authenticate`)

```http
POST https://{server}/WebUntis/jsonrpc.do?school={loginName}
Content-Type: application/json
User-Agent: untis-native/0.1

{
  "id": "1",
  "jsonrpc": "2.0",
  "method": "authenticate",
  "params": {
    "user": "max.mustermann",
    "password": "…",
    "client": "untis-native/0.1"
  }
}
```

### 3.1 The one critical rule: no `auth` object

Many WebUntis examples online nest the credentials as
`params: { auth: { user, password, client } }`. **Do not do that here.** On the deployments this
client was tested against, an `auth` object makes the server attempt to read a third element of a
two-element structure and answer

```
{"error": {"code": -8998, "message": "Index 2 out of bounds for length 2"}}
```

for *every* login attempt, with a valid password. The flat form above is the only one that works.
This is pinned by a unit test so nobody "helpfully" restores the nested shape:
`client.rs:806` `authenticate_body_has_no_auth_object`.

### 3.2 Response

```json
{ "result": {
    "sessionId": "2AE0D…",   // also arrives as Set-Cookie: JSESSIONID=…
    "personId": 1234,
    "personType": 5,
    "klassen": [ … ]          // ignored; getKlassen is called separately
} }
```

* `sessionId` is taken from the JSON body (`client.rs:143`), not from the `Set-Cookie` header —
  but the cookie jar keeps the real `JSESSIONID` anyway, and **every later request sets the
  `JSESSIONID` cookie explicitly** from `state.session_id` (`client.rs:276`). The body value and
  the cookie value are the same string on current servers.
* An empty/missing `sessionId` is a hard `UntisError::Auth("The school server did not return a
  session.")`.
* `personId`/`personType` are optional and stored; they are the fallback identity for §7.3.
  `personType` follows the Untis element-type enum: `1` class, `2` teacher, `3` subject,
  `4` room, `5` student.
* A JSON-RPC `error` object is converted to `UntisError::Auth` with a friendlier string:
  `bad credentials` / `invalid password` / `wrong password` / `invalid user` →
  *"Wrong username or password."*; a message mentioning `school` →
  *"The school rejected the login: …"*; anything else → *"Login failed: …"*
  (`friendly_auth_error`, `client.rs:775`).
* A non-JSON body (e.g. an HTML page from a reverse proxy) becomes
  *"The school server answered with HTTP {status}."* or *"Unexpected answer from the school
  server."* depending on the status code.

Immediately after a successful login the client best-effort fetches the REST bearer token
(§6). Failure there is non-fatal — older servers have no `token/new` at all
(`client.rs:163`).

### 3.3 First requests after login

`UntisClient::connect` → `authenticate`, then `app.rs::spawn_sign_in` calls
`client.classes()` (`getKlassen`). If that list is empty the UI refuses to continue
("This account has no classes"). The class list is kept by the UI, never re-requested, and is
**not** part of `MasterData` (`client.rs:380` sets `classes: Vec::new()` deliberately).

---

## 4. JSON-RPC conventions on `jsonrpc.do`

### 4.1 Envelope

```json
{ "id": "<incrementing counter as string>",
  "jsonrpc": "2.0",
  "method": "<method>",
  "params": { … } }
```

* The `id` comes from `AtomicU64` starting at 1, stringified (`client.rs:107`). It is a
  correlation id only.
* **Careful:** `getTimetable` *also* contains an `options.id` field — that one is a millisecond
  timestamp used as a **server-side cache buster** (`client.rs:402`). Two different `id`s in one
  payload for unrelated reasons.
* No batching, no notifications, no streaming. One call per HTTP POST.
* The session cookie `JSESSIONID` is added manually on every call, so a request is
  self-describing even if the cookie jar was emptied by a re-auth.

### 4.2 Serialisation: one request at a time

`request_lock: Mutex<()>` (`client.rs:38`, taken in `rpc_once` at `client.rs:262`) serialises
**all** JSON-RPC traffic for a session, because WebUntis sessions are not reliably
concurrency-safe. Consequences:

* `master()` uses `tokio::join!` over six methods (`client.rs:369`) but they queue on the same
  mutex — the join gives no parallelism, it only expresses intent.
* Worst-case latency is additive: 6 master calls + 1–4 timetable attempts + 1 substitution
  attempt, each with a 30 s timeout. A pathological server can therefore hold a "load week"
  task for minutes. Cancellation (`ComponentTask::cancel`) only discards the *result*
  (`cancel.is_cancelled()` is checked after `block_on` returns), so an abandoned request keeps
  running to completion in the background.

### 4.3 Error classification

`rpc_once` (`client.rs:261`) treats a response as "session expired" when **any** of these hold:

| Signal | Detection |
|---|---|
| HTTP 401 / 403 | `client.rs:282` |
| Body starts with `<` (an HTML login page) | `client.rs:288` |
| `error.code == -8520` | `client.rs:304` |
| `error.message` lowercased contains `not authenticated`, `session` or `authenticate` | `client.rs:299` |

> The `session`-substring test is broad — any server message that happens to contain the word
> "session" (e.g. a validation error) will trigger a full re-login + retry. See §12.

Everything else becomes `UntisError::Rpc(message)`, and `rpc()` prefixes it with the method name
(`qualify_method`, `client.rs:739`) so the UI/log says `getTimetable: Method not found` instead of
a bare message.

### 4.4 Automatic re-authentication

`rpc()` (`client.rs:242`):

1. Capture the current `session_id`.
2. `rpc_once`. On `Expired`:
3. `reauthenticate(stale_session)` — takes `token_lock`, re-checks that the session id is still
   the stale one (another task may already have refreshed it), then performs a full
   `authenticate` with the **stored username/password** (they are always kept in memory for this).
4. Retry the original call **once**. A second expiry is surfaced as
   `UntisError::SessionExpired` ("Your WebUntis session expired. Please sign in again.").

Only one retry, no exponential backoff, no retry on transport errors (offline ≠ expired).

Lock order is safe: `token_lock → request_lock` in the re-auth path, and `rpc_once` never holds
`request_lock` while acquiring `token_lock`.

### 4.5 `logout`

`client.rs:230` sends `{"method":"logout","params":{}}` and then clears the local session id
regardless of the outcome. `Expired` on logout is treated as success. The UI then deletes the
session file (`storage::StoredSession::clear`) and all in-memory state (`app.rs::finish_logout`).

---

## 5. Master data

| Method | Params | Wrapper type | Purpose |
|---|---|---|---|
| `getKlassen` | `{}` | `Vec<Entity>` | class list for login/picker (called once at sign-in) |
| `getTeachers` | `{}` | `Vec<Entity>` | teacher short/long names |
| `getSubjects` | `{}` | `Vec<Entity>` | subject names |
| `getRooms` | `{}` | `Vec<Entity>` | room names |
| `getTimegridUnits` | `{}` | `Vec<TimegridDay>` | period grid → timetable rows |
| `getCurrentSchoolyear` | `{}` | `Schoolyear` | label only |
| `getHolidays` | `{}` | `Vec<Holiday>` | "holiday" marker per day |

`client.rs:364 master()` fetches teachers, subjects, rooms, timegrid, schoolyear and holidays
together and stores the result in `Mutex<Option<Arc<MasterData>>>` for the **lifetime of the
client** (i.e. until logout or app exit — see §12 for the TTL discrepancy).

Error policy inside `master()`: every sub-call is `unwrap_or_default()`. `master()` therefore
**cannot fail**; a school that rejects `getHolidays` or `getTimegridUnits` simply gets an empty
list, and the UI falls back to lesson-derived time slots (`MasterData::time_slots`,
`models.rs:255`). Only `getCurrentSchoolyear` additionally tolerates `SessionExpired`
(`client.rs:350`).

All four entity lists share one `Entity` type:

```rust
{ "id": 42, "name": "MUE", "longName": "Müller", "orgid": 7, "orgname": "Meier" }
```

`longName` is accepted as `longName`, `longname` or `long_name` on **reads**
(`#[serde(rename = "longName", alias = "longname", alias = "long_name")]`, `models.rs:86`) —
but see §7.2 for the write side, which is case-**sensitive**.

---

## 6. REST bearer token

`src/untis/client.rs:176`

```http
GET https://{server}/WebUntis/api/token/new
Cookie: JSESSIONID={sessionId}
Accept: text/plain, application/json
```

Response handling accepts three shapes, because deployments differ:

* plain text: `eyJhbGciOi…` → used verbatim after stripping surrounding quotes
* JSON `{"token": "…"}`
* JSON `{"access_token": "…"}`

The token is cached in `SessionState::token`, invalidated on every `authenticate`, and used as
`Authorization: Bearer {token}` on REST calls (§10). An empty or unparsable answer is
`UntisError::Rpc("empty token response")`, which callers ignore (`get_json` retries the fetch and
proceeds without the header: `client.rs:566`).

> Only `news` uses REST today. Every other endpoint is JSON-RPC.

---

## 7. The timetable call

This is the part that needed the most trial and error, and it is fully encoded in
`client.rs:660–735`.

### 7.1 Request shapes, in order

The UI asks for **Monday..Friday only**: `start` = Monday of the displayed week,
`end = start + 4 days` (`app.rs::request_week`).

**(a) Modern / mobile-client shape** — `timetable_params`, `client.rs:664`

```json
{ "options": {
    "id": 1736500000000,
    "element": { "id": 42, "type": 1 },
    "startDate": 20240108,
    "endDate": 20240112,
    "showLsText": true, "showStudentgroup": true, "showLsNumber": true,
    "showSubstText": true, "showInfo": true, "showBooking": true,
    "klasseFields": ["id","name","longname","externalkey"],
    "roomFields":   ["id","name","longname","externalkey"],
    "subjectFields":["id","name","longname","externalkey"],
    "teacherFields":["id","name","longname","externalkey"]
} }
```

Everything — element **and** dates — lives inside `options`. `options.id` is the cache buster.
`type: 1` = class (`ELEMENT_TYPE_CLASS`, `client.rs:660`).

**(b) Legacy shape** — `timetable_params_legacy`, `client.rs:697`

Same as (a) but `id` / `type` / `startDate` / `endDate` are top-level and `options` carries only the
`show*`/`*Fields` hints. Used when the modern shape fails with any `UntisError::Rpc`.

**(c) Minimal shape** — `timetable_params_minimal`, `client.rs:724`

Top-level `id`/`type`/`startDate`/`endDate` and **no `options` at all**. Used when (b) also fails.

**(d) Own element** — `client.rs:424`

Last resort: retry shape (a) with the `personId`/`personType` from `authenticate`, because some
schools only allow pupils/teachers to read their *own* element and return a misleading error for
class requests.

If all four fail, the error string concatenates every attempt
(`"{first} · legacy failed: {second} · minimal failed: {third} · personal failed: {fourth}"`), which
is what the user sees in the error InfoBar and what lands in the log.

Escalation only happens for `UntisError::Rpc`. `Offline`, `Timeout`, `Transport` and
`SessionExpired` abort immediately — no point hammering a dead connection with four shapes.

### 7.2 Two hard-won server quirks

1. **`-32601 "Method not found"` does not mean the method is missing.** Some servers answer the
   modern shape with exactly that when the payload mixes top-level and `options` fields. Hence the
   escalation ladder instead of trusting the code. (Comment in `client.rs:406`.)
2. **Field names are case-sensitive.** `klasseFields`/`roomFields`/… are matched against a Java
   enum; `"longName"` makes the server throw an NPE, `"longname"` is accepted. The field list is
   therefore spelled `longname` / `externalkey` in *requests* (`client.rs:687`) while *responses*
   are parsed tolerantly (§5). This is asserted by
   `timetable_uses_options_element_shape`.

### 7.3 Response

```json
[ { "id": 991, "date": 20240108, "startTime": 800, "endTime": 845,
    "code": "cancelled", "lstext": "…", "substText": "…", "info": "…", "lsnumber": 42,
    "kl": [{ "id": 42, "name": "10a", "longName": "Class 10a" }],
    "te": [{ "id": 7, "name": "MUE" }],
    "su": [{ "id": 3, "name": "Ma", "longName": "Mathematics" }],
    "ro": [{ "id": 9, "name": "203", "orgid": 4, "orgname": "101" }] } ]
```

* `kl` / `te` / `su` / `ro` → `classes` / `teachers` / `subjects` / `rooms` (`models.rs:151`).
* `code` is `"cancelled"`, `"irregular"` or absent (`classify`, `model/week.rs:278`). Matching is
  case-insensitive, and anything unknown is treated as regular.
* `orgid`/`orgname` on a `te`/`ro` entry means "this replaced X" → rendered as `101 → 203`
  (`models.rs:113`; `build_card`, `model/week.rs:286`).
* Almost every field is `#[serde(default)]` / `Option`, because servers omit fields and send
  `null` instead of `[]`. `tolerates_null_and_missing_fields` locks that in.

---

## 8. Substitutions

`client.rs:459`

```json
{ "id": 42, "type": 1,
  "startDate": 20240108, "endDate": 20240112,
  "departmentId": 0, "filter": true }
```

Flat params (no `options` wrapper), `type: 1` = class, `departmentId: 0` = no department filter.
This method is **optional on the server side** and disabled on many deployments:

* An `error` message containing `method not found` flips
  `substitutions_available: AtomicBool` to `false` once per session, so the app stops asking
  (`client.rs:481`).
* *Every* failure path returns `Ok(Vec::new())` — substitutions are never allowed to break the
  timetable. The lesson rows already carry `code`/`substText`, which is why this is acceptable.
* Response may be either an array or `{"substitutions": [ … ]}`; both are handled
  (`client.rs:489`).
* Rows that are not already represented by a lesson are merged into the week's "Changes" list, and
  duplicates are detected by (date, time range, kind) (`model/week.rs:191`).

---

## 9. News / announcements

`client.rs:499 news(date)`:

1. In-memory cache hit for `news:{YYYYMMDD}` (TTL 60 s) → return.
2. Otherwise single-flight per key, then
   `GET /WebUntis/api/public/news/newsWidgetData?date=YYYYMMDD`.
3. On `SessionExpired`: re-authenticate once and retry the widget call.
4. If the widget yielded nothing, try `GET /WebUntis/api/rest/view/v1/messages?date=YYYYMMDD`.
5. If the widget call **failed** and both sources were empty, surface the widget error;
   otherwise return whatever was collected.
6. Store the compacted list back into the cache as a plain JSON array.

REST requests (`get_json`, `client.rs:564`) send **both** credentials:

```http
GET /WebUntis/api/public/news/newsWidgetData?date=20240108
Cookie: JSESSIONID={sessionId}
Accept: application/json
Authorization: Bearer {token}          # only if a token is available
```

401/403 → `SessionExpired` (handled by the news retry above). Any other non-2xx →
`UntisError::Rpc("… answered with HTTP {status}")`.

Parsing (`parse_news`, `src/untis/mod.rs:36`) is deliberately schema-free, because the payload
differs per server version:

* Looks for arrays under `messagesOfDay` (marks them **pinned**), `newsWidgetData`, `news`,
  `announcements`, `messages` — inside `data` if present, or at the root; a bare array is also
  accepted (that is the cached form).
* Body from the first non-empty of `text|content|message|body|description`;
  title from `title|subject|headline`; author from `author|createdBy|creator|sender`;
  date from `date|startDate|createdTime|publishDate|lastModified`.
* Dates arrive as `YYYYMMDD` ints, ISO strings, or epoch-millis — all three normalised to
  `YYYY-MM-DD` (`date_text`, `mod.rs:120`).
* HTML is stripped tag-wise and `&nbsp; &amp; &lt; &gt; &quot; &#39;` unescaped, because the UI
  renders `TextBlock`s only (`clean_text`, `mod.rs:147`).
* Entries with neither title nor body are dropped; duplicates by (title, body) are collapsed;
  pinned first, then newest date first.

---

## 10. Data encodings (used everywhere)

| Concept | Encoding | Code |
|---|---|---|
| Date | integer `YYYYMMDD` (e.g. `20240108`) | `date_to_int` / `int_to_date`, `untis/util.rs:9` |
| Time | integer `HHMM` **without** leading zeros: `800`, `1145`, `1345` | `format_time`, `util.rs:24` |
| Weekday | `1` = Monday … `7` = Sunday (timegrid `day`) | `models.rs:200` |
| Element type | `1` class, `2` teacher, `3` subject, `4` room, `5` student | `client.rs:660`, README |
| Timetable short keys | `kl`, `te`, `su`, `ro` | `models.rs:151` |
| Person type | same enum, from `authenticate` result | `client.rs:153` |

Times are printed as `{:02}:{:02}` from `value / 100` and `value % 100`, which is why `800` becomes
`08:00` and not `8:0`.

---

## 11. Caching, offline fallback and disk artefacts

### 11.1 In-memory (per session, `client.rs:622`)

| Key | TTL | Source |
|---|---|---|
| `timetable:{classId}:{startInt}:{endInt}` | 120 s | `TIMETABLE_TTL` |
| `subst:{classId}:{startInt}:{endInt}` | 120 s | `TIMETABLE_TTL` |
| `news:{YYYYMMDD}` | 60 s | `NEWS_TTL` |
| master data | *no TTL* — held for the client's lifetime | `client.rs:364` |

`Cache` is `HashMap<String, (Instant, Duration, Value)>` plus a per-key `Arc<Mutex<()>>` used as a
single-flight gate, so two identical concurrent requests share one HTTP call. Eviction is lazy:
expired entries are only swept when the map exceeds 64 entries (`client.rs:640`).
`clear_cache()` (called by the Refresh button) empties it — but **not** the master data, which has
its own `Mutex<Option<Arc<MasterData>>>` outside `Cache`.

### 11.2 UI-level week cache

`app.rs` keeps `week_cache: HashMap<WeekKey, (Instant, WeekPlan)>` with a 180 s freshness window
for already-built plans, so switching pages or paging back does not refetch. A resize-triggered
re-navigation deliberately does **not** restart a fetch
(`request_week` early-return branches).

### 11.3 Disk

| Path | Content | Protection |
|---|---|---|
| `%APPDATA%\untis-native\session.dat` | server, `loginName`, display name, username, password, default class id/name | DPAPI `CryptProtectData` (current user), magic prefix `UNT1` |
| `%APPDATA%\untis-native\settings.json` | theme | plaintext |
| `%LOCALAPPDATA%\untis-native\cache\{server}-{school}-{classId}-{YYYY_MM_DD}.json` | `CachedWeek { saved_at, master, lessons, substitutions }` | plaintext |
| `%LOCALAPPDATA%\untis-native\logs\untis.log` | method names, HTTP outcomes, server error text | plaintext, rotated at ~1.5 MB to `.log.1` |

The offline fallback lives in `app.rs::request_week`: if the week fetch fails, `storage::load_week`
is consulted and the plan is shown as `Load::Stale(plan, "… — showing the last saved timetable
instead.")`, which renders as a warning InfoBar. Only if no file exists does the page become
`Load::Failed`. Each successful week is written to that file *before* the message reaches the UI,
so the cache is warm even if the app is closed right after.

Filename sanitisation replaces every non-alphanumeric character with `_` (`cache_key`,
`storage.rs:109`), keeping the key filesystem-safe across schools/servers.

---

## 12. Findings that are worth knowing (and are mostly undocumented upstream)

These are the things discovered while building this client. Severity is about *this app's*
behaviour, not about server security.

| # | Finding | Where | Impact |
|---|---|---|---|
| 1 | `params.auth = {…}` breaks login with `-8998 "Index 2 out of bounds for length 2"`. Flat `user`/`password`/`client` is required. | `client.rs:751`, test at `:806` | Would block 100 % of logins. Now pinned by a test. |
| 2 | Timetable field names are **case-sensitive** (`longname` ok, `longName` → server NPE). Response parsing is case-tolerant, requests are not. | `client.rs:687` | Silent/opaque 500s if "fixed" to camelCase. |
| 3 | `-32601 Method not found` is returned for *valid* methods when the request mixes top-level and `options` fields. | `client.rs:406` | Why there are four request shapes. Trust the fallback, not the code. |
| 4 | Session expiry must be detected by four different signals (401/403, HTML body, code `-8520`, message keywords) — no single reliable indicator. | `client.rs:282–305` | Miss one and the app shows "Unexpected response". |
| 5 | The "session" keyword test is too broad: a server error whose text merely contains `session` triggers a full re-login + retry, costing two extra round trips and a credential resend. | `client.rs:299` | Latency/behaviour risk in rare error paths. |
| 6 | `getSubstitutions` is frequently disabled; the flag that remembers this is in memory only, so it is re-probed after every restart. | `client.rs:481` | One wasted 30 s-timeout-shaped call per session at worst. |
| 7 | README and `master()`'s doc comment claim master data is cached "15 min"; the code has **no TTL** — it lives for the whole session, and Refresh does not clear it. | `client.rs:363`, `README.md` §5 | Stale room/teacher names after a midday change require a re-login. Doc/behaviour mismatch — fix one of them. |
| 8 | The week request only covers **Mon–Fri** (`start + 4 days`), although the presentation model supports up to 7 days. | `app.rs::request_week`, `model/week.rs:120` | Saturday lessons are never fetched, so they can never appear. |
| 9 | All JSON-RPC calls are serialised by one mutex; `tokio::join!` in `master()` is therefore cosmetic. | `client.rs:38`, `:369` | Additive latency; 6 master calls cannot overlap. |
| 10 | Cancelling a background task only discards the result — the in-flight HTTP request is not aborted. | `app.rs` (`cancel.is_cancelled()` checked after `block_on`) | Paging weeks quickly leaves requests running; with `request_lock` they queue behind each other. |
| 11 | `fetch_token`/`rpc_once`/`get_json` set the `Cookie` header *manually* while `cookie_store(true)` is enabled, so the same `JSESSIONID` can be attached twice. | `client.rs:182`, `:276`, `:573` | Works on current servers; a strict proxy could reject a duplicated cookie header. Unverified — not exercised against such a proxy. |
| 12 | `https_only(true)` + `normalize_host` means an http-only or path-based school URL can never work; the scheme is dropped silently. | `client.rs:73`, `models.rs:65` | Users of such servers get "No connection". |
| 13 | `master()` swallows every sub-error, so a failing server yields empty name lists while the timetable still loads — cards then show ids/short names only. | `client.rs:369` | Degraded but not broken; no user-visible warning. |
| 14 | `options.id` (ms timestamp cache buster) and JSON-RPC `id` (counter) are unrelated but both named `id`. | `client.rs:402` vs `:107` | Confusing when reading traces; do not "deduplicate" them. |
| 15 | The password is kept in memory for the whole session because re-auth needs it; there is no refresh-token path. | `client.rs:36`, `:118` | Unavoidable with this API; DPAPI protects it at rest only. |
| 16 | `personId`/`personType` from login are the only way to read a timetable for schools that forbid class-wide access. | `client.rs:424` | Without them such users see a hard error. |

### Also worth remembering

* Retries are deliberately *not* generic: exactly one re-auth retry for JSON-RPC and for news, and
  up to four timetable shapes. No retry-on-timeout anywhere.
* Error strings are user-facing English; the method name is prefixed so a report like
  *"getTimetable: Method not found"* is actionable. Log lines contain method, error code and server
  text — never credentials or session ids (`src/logging.rs`).
* Everything network-related is UI-agnostic: `src/untis/*` has no WinUI imports, which is why the
  request-shape unit tests can run offline (`cargo test`).

---

## 13. Sequence summaries

**Cold start with a stored session**

```
storage::StoredSession::load (DPAPI) → Boot::Starting
→ POST jsonrpc.do?school=…  authenticate
→ GET  api/token/new                       (best effort, ignored on failure)
→ POST jsonrpc.do           getKlassen
→ Boot::Ready → request_week
→ POST getTeachers/getSubjects/getRooms/getTimegridUnits/getCurrentSchoolyear/getHolidays (master)
→ POST getTimetable         (shape a → b → c → own element)
→ POST getSubstitutions     (optional, may be skipped for the session afterwards)
→ write %LOCALAPPDATA%\…\cache\….json → render
```

**Session expires mid-session**

```
POST getTimetable → HTTP 401 | `<html>` | -8520 | /session/
→ reauthenticate (one task only, token_lock + stale-session check)
→ POST authenticate → new JSESSIONID + token
→ retry getTimetable once → second failure = UntisError::SessionExpired
```

**Offline**

```
spawn_background → Timeout | Offline   (no retry, no shape escalation)
→ storage::load_week(cache_key)
   hit  → Load::Stale(plan, "… showing the last saved timetable instead.")
   miss → Load::Failed(message)
```

---

## 14. Not used / unknown

* Any write API (absences, excuses, homework, exam results, class book, messaging). This client is
  read-only.
* `getClassregEvents`, `getExamTypes`, `getTeachers` by id, `getRooms` by id, `getTimetableWithAbsences`,
  `getPersonId`, `getSubstitutions` with teacher/room elements.
* The school's own login page / SSO (SAML, OIDC, "WebUntis Login"). Only the JSON-RPC
  `authenticate` path is implemented; schools that force SSO cannot be signed into.
* Whether `JSESSIONID` and the body `sessionId` are guaranteed to match on every deployment — they
  do on every server this client has been used against, but the code tolerates divergence by
  preferring the body value and re-sending it as the cookie.
