# PayShield performance report — Render Free constraints

Measured on 2026-11-29. Every number below was measured: nothing is estimated or extrapolated. Where a target was missed,
the report says so and explains why.

## Method

| | |
|---|---|
| **Constraint** | The deployment image ran in Docker with `--cpus 0.1 -m 512m --memory-swap 512m`, the Render Free instance size (512 MB, 0.1 CPU, [checked against Render's docs](https://render.com/docs/compute-plans)). App and simulator run inside that one limit, exactly as on Render. |
| **Database** | PostgreSQL 17 in a separate local container, outside the CPU limit. On Render it is Neon, also off the instance, which adds a few ms of same-region network latency per query that this test does not include. |
| **Host** | A Windows 11 laptop running Docker Desktop (WSL2). 0.1 of this CPU is not identical to 0.1 of Render's CPU, so treat these numbers as indicative of the free tier, not exact. |
| **Load generator** | Apache JMeter 5.6.3, run from Maven Central through `load-test/pom.xml`. The plan is `load-test/payshield-load.jmx`. |
| **Journey (per virtual user)** | Sign-in page → *Try the demo*, which gives each thread a **unique** guest account → then a loop: wallet page → create a top-up → health check → pay (₹100, the simulator's healthy scenario) → payment page → poll until COMPLETED → wallet API. Each step is followed by a random **1–3 s** think time. |
| **Stages** | 5, 10, 20, 50 and 100 concurrent users, 2 minutes each, after a 60 s warm-up that is not reported. The ladder **stops** when a stage exceeds 1 % errors. |
| **Container metrics** | cgroup `memory.stat` (anonymous = process memory), `memory.current` and `cpu.stat`, sampled every 2 s. |
| **App metrics** | Micrometer, read from `/actuator/metrics` as the admin. |
| **Local overrides** | Plain HTTP, so the session cookie is not `Secure`. The per-client guest-creation limit is raised, because every virtual user comes from one IP. **The per-user API rate limits stayed at their production values.** |

## Startup and memory: before and after

Startup matters most on Render Free. The instance sleeps after 15 idle minutes, and the next visitor waits for a cold start.

| Measure (512 MB / 0.1 CPU) | Before: original `app` image, default JVM | After: `render` image | Change |
|---|---:|---:|---:|
| Ready after a first start (Flyway migrates an empty DB) | **302.6 s** (app only) | **111.9 s** (app **and** simulator) | −63 % |
| Ready after a restart (warm DB, a Render wake-up) | **279.5 s** | **108.0 s** | −61 % |
| Ready, final build (fresh DB) | — | 119.4 s; Spring `application.ready.time` 109.9 s | |
| Range across all runs of the `render` image | | **108–205 s** | |

The slow end of that range came from runs while the host itself was about 67 % busy (browser, IDEs). A `--cpus 0.1` quota is a ceiling, not a reservation. Expect variance on Render's shared hardware too.
| Process memory when idle | 304–315 MiB (app only) | **318.8 MiB** anonymous (app **and** simulator) | about the same for twice the processes |
| Image size | 576 MB (app) + 471 MB (simulator) | 689 MB (one image) | −34 % in total |

Where the 171 s saved on restart came from, by ablation on the same image:

| Configuration | Ready after restart |
|---|---:|
| All optimisations | 108.0 s |
| Same, with class-data sharing switched off (`-Xshare:off`) | 169.2 s |
| Original image | 279.5 s |

- **Class-data-sharing (CDS) archive, about 61 s.** It is recorded at image build time by a training start that needs no database.
- **The rest, about 110 s.** That covers extracted jars (no nested-jar class loading), C1-only JIT (`-XX:TieredStopAtLevel=1`, so compilation stops competing with startup for 0.1 CPU), Serial GC (no GC threads), and explicit heap limits (`-Xmx200m` app, `-Xmx48m` simulator).

**Why this mattered.** A thread dump of the original image showed the `main` thread had received only 2.6 s of CPU in its first 61 s: JIT compiler threads were taking the rest of the 0.1-CPU quota. The `render` image also fixes a latent deploy blocker that its build-time startup surfaced: HikariCP timeouts written as `15s` fail to bind, because HikariCP expects milliseconds.

The same test on the **original** image showed that two default-configured JVMs would not fit 512 MB. The app used 304–315 MiB and the simulator 238 MiB when unconstrained. The explicit heap and metaspace limits are what make one container possible.

## Load test results (final build, after warm-up)

| Concurrent users | Samples | Errors | p50 | p95 | p99 | Throughput | CPU (avg, of 0.1) | Peak process memory |
|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| 5 | 224 | **0 %** | 296 ms | 2,169 ms | 3,198 ms | 1.91 req/s | 73.1 % | 353 MiB |
| 10 | 403 | **0 %** | 550 ms | 2,825 ms | 3,753 ms | 3.40 req/s | 80.8 % | 361 MiB |
| 20 | 575 | **0 %** | 1,350 ms | 4,912 ms | 6,989 ms | 4.85 req/s | 86.5 % | 360 MiB |
| 50 | 789 | **27.9 %** | 2,676 ms | 16,142 ms | 25,339 ms | 6.36 req/s | 88.8 % | 371 MiB |
| 100 | not run | | | | | | | |

The 100-user stage was not run, because 50 users exceeded the 1 % error budget.

**Maximum tested stable load: 20 concurrent users** (0 errors). At that load, latency is far above the 500 ms target. Throughput stops scaling at about 5 requests per second because the 0.1-CPU quota is saturated (86–89 % average), and memory never exceeded 375 MiB, well under the 512 MB limit. There were no restarts and no out-of-memory kills in any stage.

The 50-user failures start with database-pool timeouts: 46 HikariCP timeouts were answered as `503`. The rest is a cascade inside the test: a virtual user whose sign-in or top-up failed then makes unauthenticated or invalid follow-up calls (`401`, `400`).

Per-step latency at 10 users (p50 / p95):

| Step | p50 | p95 |
|---|---:|---:|
| Wallet API | 423 ms | 930 ms |
| Poll a top-up | 297 ms | 899 ms |
| Health check | 548 ms | 1,671 ms |
| Create a top-up | 773 ms | 2,094 ms |
| Pay | 2,041 ms | 3,544 ms |

**Pay** is the slowest step because it calls the provider synchronously. Here the provider is the simulator, sharing the same 0.1 CPU and also sending the webhook back. A real provider runs on its own hardware.

### Two bottlenecks found by load testing, and fixed

| Finding | Evidence | Fix | Measured effect |
|---|---|---|---|
| Sign-up hashed the password with bcrypt **inside** the database transaction, holding a pooled connection for the whole hash. | At 50 users, the 5-connection pool was exhausted ("Connection is not available, request timed out after 16298 ms"). | Hash first, then a short transaction (`CustomerRegistration`). Unit test: `CustomerRegistrationTest`. | Sign-ins no longer hold connections. |
| Guest accounts paid human-password bcrypt cost (factor 10) to protect a random 256-bit secret nobody ever sees. | 50 concurrent sign-ups needed far more CPU than the 30 s client timeout allows at 0.1 CPU. | Cost factor **4** for the guest secret, which is 64× cheaper and still infeasible to guess. Human passwords keep 10. IT: `GuestAccessIT`. | Guest sign-in p50 at 10 users: **3,070 ms → 141 ms**. 50-user error rate: **61.5 % → 27.9 %**. |

The before numbers come from the earlier ladder run, which had no separate warm-up stage. The comparison is indicative.

### Two production defects found by running the deployment image, and fixed

| Finding | Evidence | Fix and test |
|---|---|---|
| Under the `prod` asset chain, ES modules are served as `/{version}/js/…`, but Security allowed only `/js/**`. **Every script was redirected to the sign-in page**: the UI would have loaded with no JavaScript. Tests and JMeter missed it because neither fetches scripts. | `curl` on the prod container: `/35583512774d/js/app.js` → `302` | Allow `/{version}/js/**` (lowercase alphanumeric version only). IT `StaticAssetsIT` failed with `302` before the fix and passes after. In a real browser, the prod container now loads every module and relative import (`200`, year-long cache) with 0 console errors. |
| The **first** prediction after a cold start paid for class loading and JIT warm-up, overran the 250 ms budget, and fell back to `rules-v1`. The first visitor after every wake-up got the rules. | Browser on the prod container: "Assessed by rules-v1" on the first health check | A few hundred warm-up predictions at startup (`RiskModelConfig.warmUp`, unit test `RiskModelWarmUpTest`). After the fix: the first health check says "Assessed by risk-lr-v1", with 0 fallbacks logged. |

### Application metrics during the ladder (Micrometer)

| Meter | Value |
|---|---|
| `payshield.risk.inference` | 217 predictions, mean 66 ms; p95 503 ms (the window covers the 50-user overload); 1 budget fallback to `rules-v1` |
| ML model compute time, measured offline in the evaluation | p50 1 µs, p95 3 µs, p99 6 µs |
| `payshield.payment.settlement` (pay → wallet credit) | p50 7.1 s, p95 72.9 s. The high tail is payments whose webhook got a `503` during overload and were recovered by reconciliation after the 60 s deadline. |
| `hikaricp.connections.timeout` | 46, all in the 50-user stage |
| `http.server.requests` | 2,331 requests: 52 server errors (all `503`, all at 50 users) and 180 client errors (the cascade above) |
| JVM heap used / max | 56 MiB / 193 MiB |
| JVM non-heap | 49 MiB |
| Live threads (peak) | 23 (26) |
| `jvm.gc.pause` | 32 pauses, 18.4 s in total, longest 4.8 s. A Serial GC pause becomes slow wall time when the whole process only gets 10 % of a CPU. |

The inference wall time is mostly scheduling delay. When the process gets 10 % of a CPU, even microseconds of work wait for a time slice. The 250 ms budget did its job: one prediction fell back to the labelled rules and none failed.

### Correctness under overload (database checked after the ladder)

| Invariant | Result |
|---|---|
| Payment attempts | 218, **all** `SUCCEEDED / CREDITED` |
| Attempts with more than one CREDIT ledger entry | **0** |
| Verified successes not credited | **0** |
| Credits without a verified success | **0** |
| Wallets whose balance differs from their ledger | **0** |
| Reconciliation cases left open | **0** (3 were opened and resolved) |

Overload made the service slow and produced `503`s, but it never produced a wrong balance, a duplicate credit or an unverified state.

## Targets

| Target | Measured | Met? |
|---|---|---|
| Hosting cost ₹0/month | Render Free + Neon Free, no paid resources in `render.yaml` | Yes, by configuration. Not verified on a live deployment. |
| Peak container memory below 350 MB | Process memory 319 MiB idle; 353–371 MiB under load. Up to 375 MiB including reclaimable page cache. 512 MB limit never reached, no OOM. | Idle yes; under load **no** (+3 to +21 MiB) |
| Sustained CPU below 70 % of allocation | 73–89 % at 5–50 users | **No** |
| Warm API p95 below 500 ms | 2.2 s at 5 users | **No** |
| ML inference p95 below 200 ms | Model compute p95 3 µs. Server wall-clock p95 503 ms under overload. | Compute yes; under overload **no** |
| Unexpected API errors below 1 % | 0 % up to 20 users; 27.9 % at 50 | Yes up to 20 users |
| Duplicate wallet credits = 0 | 0 | **Yes** |
| Incorrect transaction state updates = 0 | 0 | **Yes** |
| Controlled reconciliation tests pass | Full `./mvnw verify` (see README) | **Yes** |

### Why the latency and CPU targets are missed, and what would help

The bottleneck is the **0.1 CPU quota**, shared by two JVMs (app and simulator) plus their background jobs: the health probe and reconciliation each run every 5 s. Memory has headroom. These options stay within the free tier, from cheapest:

1. **Accept demo-scale capacity.** About 20 concurrent users with no errors is enough for a portfolio demo. Document it, which this report does.
2. **Reduce background CPU.** Raising `payshield.risk.probe-interval` and `payshield.reconciliation.interval` from 5 s to 15 s cuts idle work, at the cost of slower telemetry and recovery. Not measured here.
3. **Move the simulator to its own free service.** The app would get the whole 0.1 CPU. The cost: two services share the 750 free hours, a busy month could exhaust them, and each service wakes separately. Rejected for now.
4. **Spring AOT or GraalVM native image.** These would cut startup and CPU much further, but they are significant build changes, with reflection and AOT constraints for Hibernate and Tribuo. Recommended next step if latency matters.

## Known limitations (measured, not fixed)

- **"Verifying" under CPU pressure.** With the host busy, a payment's initiation call to the co-located simulator exceeded the app's 3 s provider read timeout. The page showed *Verifying*, a status check confirmed the payment, and it was credited once, 23 s after Pay (screenshot `docs/screens/week4/17-prod-completed-phone.png`). That is correct and safe, but slow. The knobs are `payshield.provider.simupi.read-timeout`, plus `payshield.payment.not-found-grace`, which must stay at least 2 × (connect + read) and is enforced at startup. They are left unchanged here because changing them would invalidate benchmark D.
- **Cold start of 2–3+ minutes** after 15 idle minutes, from Render's wake-up plus 108–205 s of startup.
- **The simulator forgets payments when the container restarts** (it keeps its records in memory). A never-confirmed payment is re-sent with the same idempotency key, so it can't be charged twice (`PaymentFlowIT.providerNotFoundAfterTimeoutReinitiatesWithSameKey`).
- **Rate limits and the login throttle are per instance** (in memory). That's fine for one Render instance, but more instances would need a shared limiter.

## ML model evaluation

Full tables are in [`docs/evaluation-results.md`](docs/evaluation-results.md), generated by `ml-training evaluate` from synthetic simulator data. **This is not validated real-world UPI performance.**

| At the HIGH band (index ≥ 30), test split, 12,675 attempts | `risk-lr-v1` (model) | `rules-v1` (baseline) |
|---|---:|---:|
| Precision | 0.344 | 0.139 |
| Recall | 0.162 | 0.767 |
| F1 | 0.220 | 0.236 |
| False-positive rate (healthy payments warned) | **0.022** | 0.337 |
| PR-AUC (threshold-free) | **0.222** | 0.159 |
| Brier score | 0.057 | (rules give an index, not a probability) |
| Confusion matrix (TP / FP / FN / TN) | 136 / 259 / 706 / 11,574 | 646 / 3,986 / 196 / 7,847 |

- **Calibration** is close below 0.30 (for example, 0.066 predicted against 0.066 observed). Above 0.50 the model is overconfident: 0.604 predicted against 0.333 observed, in a 96-payment bin.
- **Leakage** is prevented by construction:
  - Features are only the telemetry available **before** payment (`PaymentFeatures`).
  - Splits are time-ordered and grouped by incident.
  - `LeakageTest` (ml-training) checks that no feature depends on the label or on anything after initiation, and that later data never changes an earlier example.
  - `SplitterTest` covers the splits.
- **Reading it.** The model warns far fewer healthy payments; the rules catch more incidents. Neither prevents an incident: a warning moves it from "delayed" to "deferred". Reconciliation is what makes delayed payments end correctly.

## Reproducing

```powershell
docker build -t payshield/render:local .                       # the deployment image
docker run --cpus 0.1 -m 512m --memory-swap 512m -p 127.0.0.1:58080:10000 -e PORT=10000 `
  -e SPRING_PROFILES_ACTIVE=prod,demo -e SERVER_SERVLET_SESSION_COOKIE_SECURE=false -e DATABASE_URL=... (see DEPLOYMENT.md) payshield/render:local
.\mvnw.cmd -f load-test\pom.xml verify -Dusers=10 -Dduration=120 -Dport=58080   # HTML report in load-test\target\jmeter\reports
```

**VisualVM.** Render Free exposes no JMX port, so JVM profiling is local only: attach VisualVM to the app in `docker compose up`. The numbers in this report come from cgroup accounting, Micrometer and thread dumps (`SIGQUIT`), which work the same way in the constrained container.
