# PayShield AI — MVP Implementation Plan

> **For Claude:** REQUIRED SUB-SKILL: use `executing-plans` (local: `.claude/skills/executing-plans/`) to implement this plan task by task. If the user picks subagent execution, use `subagent-driven-development`. Every task is TDD: red → green → commit. Before ticking any checkpoint, apply `verification-before-completion`.

**Goal:** Ship the PayShield AI MVP described in `PayShield-AI-Java-Project.md`: predict → warn → initiate → monitor → verify → reconcile → resolve, for simulated UPI wallet top-ups. Wallet credits are exactly-once, payment state is monotonic, and status is shown truthfully.

**Architecture:** A Spring Boot modular monolith (`app`, packages `identity`, `wallet`, `risk`, `payment`, `webhook`, `reconciliation`, `support`) on PostgreSQL. It talks over HTTP to a separately deployed provider simulator (`simulator`). Risk inference uses a frozen Tribuo logistic-regression artifact produced by `ml-training`. Feature encoding is shared between training and serving through a small pure-Java library, `risk-model`, so the two cannot drift. Database constraints plus pessimistic locks in a fixed order guard every money path. Network calls never happen while a row lock is held.

**Tech stack:** Java 21 (Temurin 21.0.13 via Maven toolchains) · Spring Boot 4.1.3 (Spring Framework 7.0, Security 7, Hibernate 7.4, Flyway 12.4, Jackson 3) · PostgreSQL 17.12 · Tribuo 4.3.2 (+ protobuf 3.25.6 pin) · Thymeleaf + Bootstrap 5.3.8 (WebJars) + vanilla ES modules · JUnit 6, Mockito 5, Testcontainers 2.0.5, WireMock 3.13.2 · Docker Compose.

**Locked decisions:** `docs/decisions.md` (D1–D5). Change a decision there first, then here.

---

## 0. How to read and run this plan

### 0.1 Conventions (apply to every task)

| Topic | Rule |
|---|---|
| Shell | PowerShell 5.1 from the repo root `C:\Users\shivraj\Desktop\PayShield` (see `windows-shell-reliability`). **Always single-quote `-D` Maven args** (`'-Dtest=MoneyTest'`); PowerShell otherwise splits them at the dot. |
| Build | Use only `.\mvnw.cmd` after Task 0.5. Maven may run on JDK 25; the toolchain forces compile, test and run onto JDK 21. |
| Test types | `*Test` = unit (Surefire, no Docker). `*IT` = integration (Failsafe, Testcontainers PostgreSQL; Docker Desktop must be running). |
| Run one unit test | `.\mvnw.cmd -pl app -am test '-Dtest=MoneyTest' '-Dsurefire.failIfNoSpecifiedTests=false'` |
| Run one IT | `.\mvnw.cmd -pl app -am verify '-Dtest=NONE' '-Dsurefire.failIfNoSpecifiedTests=false' '-Dit.test=SchemaConstraintsIT'` |
| Full gate | `.\mvnw.cmd clean verify` → `BUILD SUCCESS` |
| ML CLI JVM | Run jars on JDK 21 explicitly: `$java21 = 'C:\Program Files\Eclipse Adoptium\jdk-21.0.13.10002-hotspot\bin\java.exe'` (define it in every new shell before `& $java21 -jar ...`) |
| Money | `long` paise in domain and DB (`BIGINT`); `BigDecimal` only at API/UI edges via `Money`. Never use `double`/`float` for money, in Java or in JS. |
| Time | Inject `java.time.Clock`. **SQL never calls `now()` for business decisions** (due checks, leases, expiry); pass `:now` from the `Clock`. `DEFAULT now()` is allowed only on `created_at`-style audit columns. Store `TIMESTAMPTZ` in UTC. |
| Lock order | **`topup_intents` → `payment_attempts` → `reconciliation_cases` → `wallets`.** Every transaction that changes an attempt locks its intent first. Never hold a lock across an HTTP call. |
| JSONB | No JPA entity maps a JSONB column. Hibernate's JSON `FormatMapper` needs Jackson 2 or JSON-B, and Boot 4 ships Jackson 3. Use `JdbcClient` with `CAST(:x AS jsonb)` for `risk_assessments` and `audit_events`. |
| Errors | All API errors are `ProblemDetail` with `type = urn:payshield:problem:<code>` and a `code` property (catalogue in §0.4). No stack traces, SQL or secrets in responses. |
| Logs | Never log emails, passwords, secrets, signatures, raw webhook bodies or full request bodies. Every log line carries `[cid=<correlationId>]` (Task 3.7). |
| Style | `super-code/java`: records for data, `switch` expressions, `Optional` returns, constructor injection, no Lombok. |
| Boot 4 imports | Test slices moved packages (`org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc`, `...data.jpa.test.autoconfigure.DataJpaTest`). If an import does not resolve, fix the import. **Never downgrade Boot.** |
| Commits | One commit per task, Conventional Commits, ending with the attribution lines from the session's system reminder. Work on branch `feat/mvp`. |

### 0.2 Module and package map

```text
PayShield/
├── pom.xml                         # parent: spring-boot-starter-parent 4.1.3
├── mvnw, mvnw.cmd, .mvn/wrapper/maven-wrapper.properties
├── compose.yaml, .env.example, .gitignore, .gitattributes, .editorconfig
├── scripts/dev-env.ps1, scripts/fault-run.ps1
├── docs/decisions.md, docs/implementation-plan.md, docs/evaluation-results.md
├── risk-model/                     # pure Java + Tribuo, NO Spring
│   └── src/main/java/com/payshield/riskmodel/
│       ├── PaymentFeatures.java, FeatureEncoder.java, Standardizer.java
│       ├── ReasonCode.java, RiskPrediction.java, RiskPredictor.java
│       ├── RuleBasedRiskPredictor.java
│       ├── artifact/ModelManifest.java, ModelArtifacts.java, ModelLoadException.java
│       ├── calibration/PlattCalibrator.java
│       └── tribuo/TribuoRiskPredictor.java
├── simulator/                      # Spring Boot :8090, repackaged as *-exec.jar
│   └── src/main/java/com/payshield/simulator/
│       ├── SimulatorApplication.java, config/SimProperties.java
│       ├── api/PaymentsController.java, api/HealthController.java, api/AdminController.java
│       ├── auth/ApiKeyFilter.java, auth/AdminTokenFilter.java
│       ├── ledger/SimPayment.java, ledger/SimPaymentStore.java
│       ├── scenario/Scenario.java, scenario/ScenarioEngine.java
│       ├── webhook/WebhookSigner.java, webhook/WebhookDispatcher.java
│       └── chaos/ (pure Java, no Spring imports) Episode.java, EpisodeType.java,
│                   ChaosConfig.java, ChaosSchedule.java, Conditions.java, OutcomeModel.java
├── app/                            # Spring Boot :8080
│   └── src/main/java/com/payshield/
│       ├── PayShieldApplication.java
│       ├── common/ (money/Money.java, money/MoneyFormatter.java, error/*, audit/AuditLog.java,
│       │            web/CorrelationIdFilter.java, time/ClockConfig.java)
│       ├── config/ (SecurityConfig.java, SchedulingConfig.java, PayShieldProperties.java)
│       ├── identity/  wallet/  risk/  payment/  webhook/  reconciliation/  support/  web/
│       └── resources/ application.yml, application-test.yml, db/migration/V*.sql,
│                      templates/**, static/{css,js,fonts}/**, models/risk-lr-v1/**
└── ml-training/                    # CLI (executable jar): generate | train | evaluate | benchmark
    └── src/main/java/com/payshield/mltraining/
        ├── Cli.java, dataset/{DatasetGenerator, TelemetryObserver, Example, Splitter}.java
        ├── train/{Trainer, Metrics}.java, benchmark/Benchmark.java
```

**Deviation from spec §12 (deliberate):** a 4th module, `risk-model`, holds the feature schema, encoding, standardisation, calibration and predictor. Training and serving import the same code, which removes the training/serving-skew bug class. It has no Spring dependency.

**Package-scan safety:** the simulator's root package is `com.payshield.simulator` and it is never placed on `app`'s classpath. `ml-training` depends on the simulator's *plain* jar only for `com.payshield.simulator.chaos` (pure Java), with all transitive dependencies excluded.

### 0.3 Configuration keys (final shape; each task adds its section)

```yaml
payshield:
  scheduling.enabled: true            # false in application-test.yml; tests drive jobs directly
  topup:
    intent-ttl: 15m
    min-paise: 100                    # ₹1
    max-paise: 1000000                # ₹10,000 (MVP default)
  risk:
    assessment-ttl: 30s
    telemetry-stale-after: 15s
    recheck-cooldown: 5s
    inference-budget: 250ms
    bands: { medium-from: 30, high-from: 60 }
    provider-missing-floor: MEDIUM
    hard-outage: { consecutive-failures: 3, error-rate: 0.5, window: 60s }
    probe-interval: 5s
    model-location: classpath:models/risk-lr-v1/
  payment:
    provider: simupi
    confirmation-deadline: 60s        # ML label deadline and first overdue check
    status-check-cooldown: 5s
  provider.simupi:
    base-url: http://localhost:8090
    api-key: ${SIM_API_KEY}
    connect-timeout: 1s
    read-timeout: 3s
  webhook:
    secrets: ${PAYSHIELD_WEBHOOK_SECRET},${PAYSHIELD_WEBHOOK_SECRET_NEXT:}
    tolerance: 300s
    max-body-bytes: 65536
  reconciliation:
    enabled: true
    interval: 5s
    batch-size: 20
    lease: 30s
    backoff-initial: 5s
    backoff-max: 5m
    escalate-after: 30m
```

### 0.4 Problem catalogue (`com.payshield.common.error.ErrorCode`)

| Code | HTTP | When |
|---|---|---|
| `VALIDATION_FAILED` | 400 | Bean Validation failure |
| `IDEMPOTENCY_KEY_MISSING` | 400 | Mutating endpoint without a valid `Idempotency-Key` (8–64 chars `[A-Za-z0-9-]`) |
| `AMOUNT_OUT_OF_RANGE` | 422 | Outside `min-paise`..`max-paise` |
| `NOT_FOUND` | 404 | Unknown id **or one owned by another customer** (never 403, which would leak existence) |
| `IDEMPOTENCY_KEY_REUSED` | 409 | Same key, different request hash |
| `INTENT_NOT_PAYABLE` | 409 | Intent `CLOSED`/`EXPIRED`, or already has a live attempt that is not this one |
| `RISK_ASSESSMENT_REQUIRED` | 409 | `/pay` with no assessment |
| `RISK_ASSESSMENT_EXPIRED` | 409 | Latest assessment older than 30 s |
| `ACKNOWLEDGEMENT_REQUIRED` | 409 | HIGH/UNKNOWN without `acknowledgeRisk=true` |
| `HARD_OUTAGE` | 409 | Assessment flagged hard outage |
| `RECHECK_TOO_SOON` / `STATUS_CHECK_TOO_SOON` | 429 | Cooldown (adds a `Retry-After` header) |
| `INTERNAL` | 500 | Anything unexpected (generic detail text only) |

---

## Phase 0 — Scaffold and verification gates (Week 1, day 1)

### Task 0.1: Branch, ignore rules, editor config

**Files:**
- Create: `.gitignore`, `.gitattributes`, `.editorconfig`

**Step 1: Create branch**

Run: `git switch -c feat/mvp`
Expected: `Switched to a new branch 'feat/mvp'`

**Step 2: Write `.gitignore`**

```gitignore
target/
*.class
*.log
.idea/
*.iml
.vscode/
.env
.mvn/wrapper/maven-wrapper.jar
ml-training/out/
.claude/settings.local.json
```

**Step 3: Write `.gitattributes`**

```gitattributes
* text=auto eol=lf
*.cmd text eol=crlf
*.ps1 text eol=crlf
*.woff2 binary
*.tribuo binary
*.zip binary
```

**Step 4: Write `.editorconfig`**

```ini
root = true
[*]
charset = utf-8
end_of_line = lf
insert_final_newline = true
indent_style = space
indent_size = 4
[*.{yml,yaml,json,html,css,js}]
indent_size = 2
[*.{cmd,ps1}]
end_of_line = crlf
```

**Step 5: Commit**

```powershell
git add .gitignore .gitattributes .editorconfig CLAUDE.md PayShield-Execution-Commands.md docs/
git commit -m "chore: repo hygiene, locked decisions and implementation plan"
```

### Task 0.2: Maven toolchains (JDK 21 pin)

**Files:**
- Create: `%USERPROFILE%\.m2\toolchains.xml` (user machine config, not committed)

**Step 1: Verify the JDK path exists**

Run: `Test-Path 'C:\Program Files\Eclipse Adoptium\jdk-21.0.13.10002-hotspot\bin\javac.exe'`
Expected: `True`

**Step 2: Write `toolchains.xml`**

```powershell
New-Item -ItemType Directory -Force "$env:USERPROFILE\.m2" | Out-Null
@'
<?xml version="1.0" encoding="UTF-8"?>
<toolchains>
  <toolchain>
    <type>jdk</type>
    <provides>
      <version>21</version>
      <vendor>temurin</vendor>
    </provides>
    <configuration>
      <jdkHome>C:\Program Files\Eclipse Adoptium\jdk-21.0.13.10002-hotspot</jdkHome>
    </configuration>
  </toolchain>
</toolchains>
'@ | Out-File -Encoding ascii "$env:USERPROFILE\.m2\toolchains.xml"
```

Expected: file exists. No commit (machine config). Record in README later (Task 4.6).

### Task 0.3: Bootstrap Maven 3.9.16 (one-off, verified download)

**Step 1: Download and verify SHA-512**

```powershell
$tmp = "$env:TEMP\payshield-maven-bootstrap"; New-Item -ItemType Directory -Force $tmp | Out-Null
$url = 'https://archive.apache.org/dist/maven/maven-3/3.9.16/binaries/apache-maven-3.9.16-bin.zip'
Invoke-WebRequest $url -OutFile "$tmp\maven.zip" -UseBasicParsing
Invoke-WebRequest "$url.sha512" -OutFile "$tmp\maven.zip.sha512" -UseBasicParsing
$expected = ((Get-Content "$tmp\maven.zip.sha512" -Raw).Trim() -split '\s+')[0].ToLower()
$actual = (Get-FileHash "$tmp\maven.zip" -Algorithm SHA512).Hash.ToLower()
if ($expected -ne $actual) { throw "SHA-512 mismatch: $actual" } else { 'SHA-512 OK' }
Expand-Archive "$tmp\maven.zip" -DestinationPath $tmp -Force
& "$tmp\apache-maven-3.9.16\bin\mvn.cmd" -v
```

Expected: `SHA-512 OK`, then `Apache Maven 3.9.16`. If the hashes differ, **stop**: do not proceed with an unverified binary.

### Task 0.4: Parent POM and module skeletons

**Files:**
- Create: `pom.xml`, `risk-model/pom.xml`, `simulator/pom.xml`, `app/pom.xml`, `ml-training/pom.xml`
- Create: `app/src/main/java/com/payshield/PayShieldApplication.java`
- Create: `simulator/src/main/java/com/payshield/simulator/SimulatorApplication.java`
- Create: `ml-training/src/main/java/com/payshield/mltraining/Cli.java`
- Create: `risk-model/src/main/java/com/payshield/riskmodel/package-info.java`

**Step 1: Write `pom.xml` (parent)**

```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
  <modelVersion>4.0.0</modelVersion>
  <parent>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-parent</artifactId>
    <version>4.1.3</version>
    <relativePath/>
  </parent>

  <groupId>com.payshield</groupId>
  <artifactId>payshield-parent</artifactId>
  <version>0.1.0-SNAPSHOT</version>
  <packaging>pom</packaging>
  <name>PayShield AI</name>

  <modules>
    <module>risk-model</module>
    <module>simulator</module>
    <module>app</module>
    <module>ml-training</module>
  </modules>

  <properties>
    <java.version>21</java.version>
    <maven.compiler.release>21</maven.compiler.release>
    <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
    <!-- D1: Tribuo 4.3.2 is compiled against protobuf 3.25.6; Boot 4.1.3 would pull 4.36.2. -->
    <protobuf-java.version>3.25.6</protobuf-java.version>
    <tribuo.version>4.3.2</tribuo.version>
    <bootstrap.version>5.3.8</bootstrap.version>
    <bootstrap-icons.version>1.13.2</bootstrap-icons.version>
    <wiremock.version>3.13.2</wiremock.version>
    <springdoc.version>3.2.1</springdoc.version>
  </properties>

  <dependencyManagement>
    <dependencies>
      <dependency><groupId>com.payshield</groupId><artifactId>risk-model</artifactId><version>${project.version}</version></dependency>
      <dependency><groupId>com.payshield</groupId><artifactId>simulator</artifactId><version>${project.version}</version></dependency>
      <dependency><groupId>org.tribuo</groupId><artifactId>tribuo-core</artifactId><version>${tribuo.version}</version></dependency>
      <dependency><groupId>org.tribuo</groupId><artifactId>tribuo-classification-core</artifactId><version>${tribuo.version}</version></dependency>
      <dependency><groupId>org.tribuo</groupId><artifactId>tribuo-classification-sgd</artifactId><version>${tribuo.version}</version></dependency>
      <dependency><groupId>org.webjars</groupId><artifactId>bootstrap</artifactId><version>${bootstrap.version}</version></dependency>
      <dependency><groupId>org.webjars.npm</groupId><artifactId>bootstrap-icons</artifactId><version>${bootstrap-icons.version}</version></dependency>
      <dependency><groupId>org.wiremock</groupId><artifactId>wiremock-standalone</artifactId><version>${wiremock.version}</version></dependency>
      <dependency><groupId>org.springdoc</groupId><artifactId>springdoc-openapi-starter-webmvc-ui</artifactId><version>${springdoc.version}</version></dependency>
    </dependencies>
  </dependencyManagement>

  <build>
    <plugins>
      <plugin>
        <groupId>org.apache.maven.plugins</groupId>
        <artifactId>maven-toolchains-plugin</artifactId>
        <version>3.2.0</version>
        <executions><execution><goals><goal>toolchain</goal></goals></execution></executions>
        <configuration><toolchains><jdk><version>21</version></jdk></toolchains></configuration>
      </plugin>
      <plugin>
        <groupId>org.apache.maven.plugins</groupId>
        <artifactId>maven-enforcer-plugin</artifactId>
        <executions>
          <execution>
            <id>enforce-build-env</id>
            <goals><goal>enforce</goal></goals>
            <configuration>
              <rules>
                <requireMavenVersion><version>[3.9.16,4)</version></requireMavenVersion>
                <requireJavaVersion><version>[21,)</version></requireJavaVersion>
                <banDuplicatePomDependencyVersions/>
              </rules>
            </configuration>
          </execution>
        </executions>
      </plugin>
      <plugin>
        <groupId>org.apache.maven.plugins</groupId>
        <artifactId>maven-failsafe-plugin</artifactId>
        <executions><execution><goals><goal>integration-test</goal><goal>verify</goal></goals></execution></executions>
      </plugin>
    </plugins>
  </build>
</project>
```

**Step 2: Write `risk-model/pom.xml`**

```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0" xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
  <modelVersion>4.0.0</modelVersion>
  <parent><groupId>com.payshield</groupId><artifactId>payshield-parent</artifactId><version>0.1.0-SNAPSHOT</version></parent>
  <artifactId>risk-model</artifactId>
  <dependencies>
    <dependency><groupId>org.tribuo</groupId><artifactId>tribuo-core</artifactId></dependency>
    <dependency><groupId>org.tribuo</groupId><artifactId>tribuo-classification-core</artifactId></dependency>
    <dependency><groupId>org.tribuo</groupId><artifactId>tribuo-classification-sgd</artifactId></dependency>
    <dependency><groupId>tools.jackson.core</groupId><artifactId>jackson-databind</artifactId></dependency>
    <dependency><groupId>org.junit.jupiter</groupId><artifactId>junit-jupiter</artifactId><scope>test</scope></dependency>
    <dependency><groupId>org.assertj</groupId><artifactId>assertj-core</artifactId><scope>test</scope></dependency>
  </dependencies>
</project>
```

**Step 3: Write `simulator/pom.xml`**

```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0" xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
  <modelVersion>4.0.0</modelVersion>
  <parent><groupId>com.payshield</groupId><artifactId>payshield-parent</artifactId><version>0.1.0-SNAPSHOT</version></parent>
  <artifactId>simulator</artifactId>
  <dependencies>
    <dependency><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-webmvc</artifactId></dependency>
    <dependency><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-restclient</artifactId></dependency>
    <dependency><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-validation</artifactId></dependency>
    <dependency><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-actuator</artifactId></dependency>
    <dependency><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-webmvc-test</artifactId><scope>test</scope></dependency>
    <dependency><groupId>org.wiremock</groupId><artifactId>wiremock-standalone</artifactId><scope>test</scope></dependency>
    <dependency><groupId>org.awaitility</groupId><artifactId>awaitility</artifactId><scope>test</scope></dependency>
  </dependencies>
  <build>
    <plugins>
      <plugin>
        <groupId>org.springframework.boot</groupId>
        <artifactId>spring-boot-maven-plugin</artifactId>
        <!-- keep the plain jar as the main artifact so ml-training can reuse the chaos package -->
        <executions><execution><id>repackage</id><goals><goal>repackage</goal></goals><configuration><classifier>exec</classifier></configuration></execution></executions>
      </plugin>
    </plugins>
  </build>
</project>
```

**Step 4: Write `app/pom.xml`**

```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0" xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
  <modelVersion>4.0.0</modelVersion>
  <parent><groupId>com.payshield</groupId><artifactId>payshield-parent</artifactId><version>0.1.0-SNAPSHOT</version></parent>
  <artifactId>app</artifactId>
  <dependencies>
    <dependency><groupId>com.payshield</groupId><artifactId>risk-model</artifactId></dependency>
    <dependency><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-webmvc</artifactId></dependency>
    <dependency><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-thymeleaf</artifactId></dependency>
    <dependency><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-security</artifactId></dependency>
    <dependency><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-validation</artifactId></dependency>
    <dependency><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-data-jpa</artifactId></dependency>
    <dependency><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-flyway</artifactId></dependency>
    <dependency><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-restclient</artifactId></dependency>
    <dependency><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-actuator</artifactId></dependency>
    <dependency><groupId>org.flywaydb</groupId><artifactId>flyway-database-postgresql</artifactId></dependency>
    <dependency><groupId>org.postgresql</groupId><artifactId>postgresql</artifactId><scope>runtime</scope></dependency>
    <dependency><groupId>org.webjars</groupId><artifactId>bootstrap</artifactId></dependency>
    <dependency><groupId>org.webjars.npm</groupId><artifactId>bootstrap-icons</artifactId></dependency>
    <dependency><groupId>org.webjars</groupId><artifactId>webjars-locator-lite</artifactId></dependency>

    <dependency><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-webmvc-test</artifactId><scope>test</scope></dependency>
    <dependency><groupId>org.springframework.boot</groupId><artifactId>spring-boot-testcontainers</artifactId><scope>test</scope></dependency>
    <dependency><groupId>org.testcontainers</groupId><artifactId>testcontainers-postgresql</artifactId><scope>test</scope></dependency>
    <dependency><groupId>org.springframework.security</groupId><artifactId>spring-security-test</artifactId><scope>test</scope></dependency>
    <dependency><groupId>org.wiremock</groupId><artifactId>wiremock-standalone</artifactId><scope>test</scope></dependency>
    <dependency><groupId>org.awaitility</groupId><artifactId>awaitility</artifactId><scope>test</scope></dependency>
  </dependencies>
  <build>
    <plugins>
      <plugin><groupId>org.springframework.boot</groupId><artifactId>spring-boot-maven-plugin</artifactId></plugin>
    </plugins>
  </build>
</project>
```

**Step 5: Write `ml-training/pom.xml`**

```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0" xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
  <modelVersion>4.0.0</modelVersion>
  <parent><groupId>com.payshield</groupId><artifactId>payshield-parent</artifactId><version>0.1.0-SNAPSHOT</version></parent>
  <artifactId>ml-training</artifactId>
  <dependencies>
    <dependency><groupId>com.payshield</groupId><artifactId>risk-model</artifactId></dependency>
    <dependency>
      <groupId>com.payshield</groupId><artifactId>simulator</artifactId>
      <!-- only com.payshield.simulator.chaos (pure Java) is used -->
      <exclusions><exclusion><groupId>*</groupId><artifactId>*</artifactId></exclusion></exclusions>
    </dependency>
    <dependency><groupId>org.junit.jupiter</groupId><artifactId>junit-jupiter</artifactId><scope>test</scope></dependency>
    <dependency><groupId>org.assertj</groupId><artifactId>assertj-core</artifactId><scope>test</scope></dependency>
  </dependencies>
  <build>
    <plugins>
      <plugin>
        <groupId>org.springframework.boot</groupId>
        <artifactId>spring-boot-maven-plugin</artifactId>
        <configuration><mainClass>com.payshield.mltraining.Cli</mainClass></configuration>
        <executions><execution><goals><goal>repackage</goal></goals></execution></executions>
      </plugin>
    </plugins>
  </build>
</project>
```

**Step 6: Write the entry points**

```java
// app/src/main/java/com/payshield/PayShieldApplication.java
package com.payshield;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class PayShieldApplication {
    public static void main(String[] args) { SpringApplication.run(PayShieldApplication.class, args); }
}
```

```java
// simulator/src/main/java/com/payshield/simulator/SimulatorApplication.java
package com.payshield.simulator;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class SimulatorApplication {
    public static void main(String[] args) { SpringApplication.run(SimulatorApplication.class, args); }
}
```

```java
// ml-training/src/main/java/com/payshield/mltraining/Cli.java
package com.payshield.mltraining;

public final class Cli {
    public static void main(String[] args) {
        System.out.println("usage: generate | train | evaluate | benchmark");
    }
}
```

```java
// risk-model/src/main/java/com/payshield/riskmodel/package-info.java
/** Feature schema, encoding and predictors shared by app (serving) and ml-training (training). No Spring. */
package com.payshield.riskmodel;
```

**Step 7: Compile with the bootstrap Maven**

Run: `& "$env:TEMP\payshield-maven-bootstrap\apache-maven-3.9.16\bin\mvn.cmd" -q test-compile`
Expected: exit code 0, no output (with `-q`). Run again without `-q` and confirm a log line `Toolchain in maven-compiler-plugin: JDK[C:\Program Files\Eclipse Adoptium\jdk-21.0.13.10002-hotspot]`.

**Step 8: Commit**

```powershell
git add pom.xml risk-model simulator app ml-training
git commit -m "build: multi-module Maven skeleton on Spring Boot 4.1.3 with JDK 21 toolchain"
```

### Task 0.5: Maven Wrapper (only-script, checksum-pinned)

**Files:**
- Create: `mvnw`, `mvnw.cmd`, `.mvn/wrapper/maven-wrapper.properties`

**Step 1: Generate the wrapper**

```powershell
& "$env:TEMP\payshield-maven-bootstrap\apache-maven-3.9.16\bin\mvn.cmd" -N '-Dmaven=3.9.16' '-Dtype=only-script' org.apache.maven.plugins:maven-wrapper-plugin:3.3.4:wrapper
```

Expected: `mvnw`, `mvnw.cmd`, `.mvn/wrapper/maven-wrapper.properties` created; **no** `maven-wrapper.jar`.

**Step 2: Pin the distribution checksum**

```powershell
$sha = (Get-FileHash "$env:TEMP\payshield-maven-bootstrap\maven.zip" -Algorithm SHA256).Hash.ToLower()
Add-Content -Encoding ascii .mvn\wrapper\maven-wrapper.properties "distributionSha256Sum=$sha"
Get-Content .mvn\wrapper\maven-wrapper.properties
```

Expected: `distributionUrl=https://repo.maven.apache.org/maven2/org/apache/maven/apache-maven/3.9.16/apache-maven-3.9.16-bin.zip`, `distributionType=only-script`, `distributionSha256Sum=<64 hex>`.

**Step 3: Verify the wrapper end-to-end**

Run: `.\mvnw.cmd -v` then `.\mvnw.cmd -q test-compile`
Expected: `Apache Maven 3.9.16`; compile exit 0. If the wrapper reports a checksum mismatch, recompute the hash from `%USERPROFILE%\.m2\wrapper\dists\...\apache-maven-3.9.16-bin.zip`. **Do not delete the line.**

**Step 4: Commit**

```powershell
git add mvnw mvnw.cmd .mvn
git commit -m "build: add Maven Wrapper 3.3.4 (only-script, Maven 3.9.16, sha256-pinned)"
```

### Task 0.6: Docker Compose (PostgreSQL), env template, base app config

**Files:**
- Create: `compose.yaml`, `.env.example`, `scripts/dev-env.ps1`
- Create: `app/src/main/resources/application.yml`, `app/src/test/resources/application-test.yml`

**Step 1: Write `compose.yaml`**

```yaml
name: payshield
services:
  postgres:
    image: postgres:17.12-alpine
    environment:
      POSTGRES_DB: payshield
      POSTGRES_USER: ${POSTGRES_USER:-payshield}
      POSTGRES_PASSWORD: ${POSTGRES_PASSWORD:?set POSTGRES_PASSWORD in .env}
    ports: ["127.0.0.1:5432:5432"]
    volumes: [pgdata:/var/lib/postgresql/data]
    healthcheck:
      test: ["CMD-SHELL", "pg_isready -U $${POSTGRES_USER} -d payshield"]
      interval: 5s
      timeout: 3s
      retries: 12
volumes:
  pgdata:
```

**Step 2: Write `.env.example` (placeholders only; never real values)**

```dotenv
POSTGRES_USER=payshield
POSTGRES_PASSWORD=change-me-local-only
SIM_API_KEY=replace-with-32-plus-random-chars
SIM_ADMIN_TOKEN=replace-with-32-plus-random-chars
PAYSHIELD_WEBHOOK_SECRET=replace-with-32-plus-random-chars
PAYSHIELD_WEBHOOK_SECRET_NEXT=
PAYSHIELD_DEMO_CUSTOMER_PASSWORD=replace-me
PAYSHIELD_DEMO_ADMIN_PASSWORD=replace-me
```

**Step 3: Write `scripts/dev-env.ps1`** (loads `.env` into the current PowerShell process; dot-source it)

```powershell
# Usage: . .\scripts\dev-env.ps1
if (-not (Test-Path .env)) { throw 'Copy .env.example to .env and fill in local values first.' }
Get-Content .env | Where-Object { $_ -match '^\s*[A-Z0-9_]+=' } | ForEach-Object {
    $k, $v = $_ -split '=', 2
    [Environment]::SetEnvironmentVariable($k.Trim(), $v.Trim(), 'Process')
}
Write-Host 'PayShield env loaded (values not printed).'
```

**Step 4: Write `app/src/main/resources/application.yml` (base)**

```yaml
spring:
  application.name: payshield-app
  threads.virtual.enabled: true
  datasource:
    url: jdbc:postgresql://${POSTGRES_HOST:localhost}:5432/payshield
    username: ${POSTGRES_USER:payshield}
    password: ${POSTGRES_PASSWORD:}
  jpa:
    open-in-view: false
    hibernate.ddl-auto: validate
    properties.hibernate.jdbc.time_zone: UTC
  flyway.enabled: true
server:
  port: 8080
  error:
    whitelabel.enabled: false
    include-stacktrace: never
    include-message: never
management:
  endpoints.web.exposure.include: health,info,metrics
  endpoint.health:
    probes.enabled: true
    show-details: when-authorized
logging:
  pattern.level: "%5p [cid=%X{correlationId:-}]"
payshield:
  scheduling.enabled: true
```

**Step 5: Write `app/src/test/resources/application-test.yml`**

```yaml
payshield:
  scheduling.enabled: false
  provider.simupi:
    api-key: test-sim-api-key-000000000000000000
  webhook:
    secrets: whsec_test_primary_00000000000000000,whsec_test_next_000000000000000000
logging.level.com.payshield: DEBUG
```

**Step 6: Start PostgreSQL**

```powershell
Copy-Item .env.example .env   # then edit .env: set POSTGRES_PASSWORD etc. to local random values
docker compose up -d postgres
docker compose ps
```

Expected: `postgres` is `running (healthy)` within about 30 s.

**Step 7: Commit**

```powershell
git add compose.yaml .env.example scripts/dev-env.ps1 app/src/main/resources/application.yml app/src/test/resources/application-test.yml
git commit -m "build: compose PostgreSQL 17.12, env template, base app config"
```

### Task 0.7: Testcontainers smoke IT (verification gate D1-3)

**Files:**
- Create: `app/src/test/java/com/payshield/support/TestcontainersConfiguration.java`
- Create: `app/src/test/java/com/payshield/support/IntegrationTest.java`
- Test: `app/src/test/java/com/payshield/PostgresSmokeIT.java`

**Step 1: Write the test support**

```java
package com.payshield.support;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.postgresql.PostgreSQLContainer;   // Testcontainers 2.x package
import org.testcontainers.utility.DockerImageName;

@TestConfiguration(proxyBeanMethods = false)
public class TestcontainersConfiguration {
    public static final DockerImageName POSTGRES = DockerImageName.parse("postgres:17.12-alpine");

    @Bean
    @ServiceConnection
    PostgreSQLContainer postgres() {
        return new PostgreSQLContainer(POSTGRES);
    }
}
```

```java
package com.payshield.support;

import java.lang.annotation.*;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;

/** One shared meta-annotation keeps the Spring test context (and its container) cached across ITs. */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(TestcontainersConfiguration.class)
public @interface IntegrationTest {}
```

**Step 2: Write the failing IT**

```java
package com.payshield;

import static org.assertj.core.api.Assertions.assertThat;

import com.payshield.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

@IntegrationTest
class PostgresSmokeIT {
    @Autowired JdbcClient jdbc;

    @Test
    void connectsToPostgres17() {
        String version = jdbc.sql("select version()").query(String.class).single();
        assertThat(version).startsWith("PostgreSQL 17");
    }
}
```

**Step 3: Run it**

Run: `.\mvnw.cmd -pl app -am verify '-Dtest=NONE' '-Dsurefire.failIfNoSpecifiedTests=false' '-Dit.test=PostgresSmokeIT'`
Expected now: FAIL if Docker is stopped (`Could not find a valid Docker environment`). Start Docker Desktop and rerun.
Expected: PASS. If `org.testcontainers.postgresql.PostgreSQLContainer` does not resolve, use `org.testcontainers.containers.PostgreSQLContainer<?>` and note it in `docs/decisions.md`.

**Step 4: Commit**

```powershell
git add app/src/test
git commit -m "test: Testcontainers PostgreSQL smoke IT and shared IntegrationTest annotation"
```

### Task 0.8: Tribuo + protobuf compatibility spike (verification gate D1-1)

**Files:**
- Test: `app/src/test/java/com/payshield/risk/TribuoSpikeTest.java`
- No POM change: Tribuo reaches `app` transitively through `risk-model` (Task 0.4), which is exactly the classpath under test.

**Step 1: Write the test**

```java
package com.payshield.risk;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.SplittableRandom;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.tribuo.Model;
import org.tribuo.MutableDataset;
import org.tribuo.classification.Label;
import org.tribuo.classification.LabelFactory;
import org.tribuo.classification.sgd.linear.LogisticRegressionTrainer;
import org.tribuo.impl.ArrayExample;
import org.tribuo.provenance.SimpleDataSourceProvenance;

/** D1 gate: Tribuo 4.3.2 must train, protobuf-serialize and reload on the app classpath (Boot 4 BOM). */
class TribuoSpikeTest {
    private static final String[] NAMES = {"errors", "latency"};
    @TempDir Path tmp;

    @Test
    void trainSerializeReloadPredictIdentically() throws Exception {
        var factory = new LabelFactory();
        var data = new MutableDataset<Label>(new SimpleDataSourceProvenance("spike", factory), factory);
        var rnd = new SplittableRandom(42);
        for (int i = 0; i < 400; i++) {
            double latency = rnd.nextDouble(), errors = rnd.nextDouble();
            String label = latency + errors > 1.1 ? "DELAYED" : "ON_TIME";
            data.add(new ArrayExample<>(new Label(label), NAMES, new double[]{errors, latency}));
        }
        Model<Label> model = new LogisticRegressionTrainer().train(data);

        Path file = tmp.resolve("spike.tribuo");
        model.serializeToFile(file);
        Model<Label> reloaded = Model.deserializeFromFile(file).castModel(Label.class);

        var probe = new ArrayExample<>(LabelFactory.UNKNOWN_LABEL, NAMES, new double[]{0.9, 0.9});
        double before = model.predict(probe).getOutputScores().get("DELAYED").getScore();
        double after = reloaded.predict(probe).getOutputScores().get("DELAYED").getScore();

        assertThat(after).isEqualTo(before);
        assertThat(before).isGreaterThan(0.5);
    }
}
```

**Step 2: Run it**

Run: `.\mvnw.cmd -pl app -am test '-Dtest=TribuoSpikeTest' '-Dsurefire.failIfNoSpecifiedTests=false'`
Expected: PASS.

**Step 3: Prove which protobuf is on the classpath**

Run: `.\mvnw.cmd -pl app dependency:tree '-Dincludes=com.google.protobuf'`
Expected: `com.google.protobuf:protobuf-java:jar:3.25.6:compile`.

**Step 4: (Evidence) show that the pin matters**

Temporarily comment out `<protobuf-java.version>` in `pom.xml`, rerun Step 2, and note the result (PASS or the exact exception) under D1 in `docs/decisions.md`. Then **restore the pin**.

**Step 5: Commit**

```powershell
git add app/src/test/java/com/payshield/risk/TribuoSpikeTest.java docs/decisions.md
git commit -m "test: Tribuo 4.3.2 protobuf round-trip gate on Boot 4 classpath"
```

> **Gate:** do not start Phase 2 ML tasks until Tasks 0.7 and 0.8 are green.

---

## Phase 1 — Week 1: ledger, intents, simulator (healthy), normal top-up, UI foundation

**Week-1 deliverable (spec §21):** a normal simulated payment completes end-to-end with an auditable ledger. In Week 1, confirmation arrives through the customer's **Check status** action (provider lookup). Webhooks come in Week 3.

### Task 1.1: `Money` — paise ⇄ rupees and Indian formatting

**Files:**
- Create: `app/src/main/java/com/payshield/common/money/Money.java`
- Create: `app/src/main/java/com/payshield/common/money/MoneyFormatter.java`
- Test: `app/src/test/java/com/payshield/common/money/MoneyTest.java`

**Step 1: Write the failing test**

```java
package com.payshield.common.money;

import static org.assertj.core.api.Assertions.*;

import java.math.BigDecimal;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.api.Test;

class MoneyTest {
    @ParameterizedTest
    @CsvSource({
        "0, ₹0.00", "5, ₹0.05", "50000, ₹500.00", "100000, ₹1,000.00",
        "12000000, ₹1,20,000.00", "123456789, ₹12,34,567.89", "100000000000, ₹1,00,00,00,000.00", "-50000, -₹500.00"
    })
    void formatsWithIndianGrouping(long paise, String expected) {
        assertThat(Money.formatInr(paise)).isEqualTo(expected);
    }

    @ParameterizedTest
    @CsvSource({"500, 50000", "500.1, 50010", "500.01, 50001", "500.10, 50010", "0.01, 1"})
    void convertsRupeesToPaiseExactly(String rupees, long paise) {
        assertThat(Money.toPaise(new BigDecimal(rupees))).isEqualTo(paise);
    }

    @Test
    void rejectsSubPaise() {
        assertThatIllegalArgumentException().isThrownBy(() -> Money.toPaise(new BigDecimal("500.001")));
    }

    @Test
    void convertsPaiseToRupeesWithScale2() {
        assertThat(Money.toRupees(50001)).isEqualByComparingTo("500.01").hasScaleOf(2);
    }
}
```

**Step 2: Run it** — `.\mvnw.cmd -pl app -am test '-Dtest=MoneyTest' '-Dsurefire.failIfNoSpecifiedTests=false'` → FAIL (`Money` missing).

**Step 3: Implement**

```java
package com.payshield.common.money;

import java.math.BigDecimal;
import java.util.Objects;

/** INR as long paise. java.text.DecimalFormat cannot do Indian grouping (it honours only one grouping size). */
public final class Money {
    private Money() {}

    public static long toPaise(BigDecimal rupees) {
        Objects.requireNonNull(rupees, "rupees");
        if (rupees.stripTrailingZeros().scale() > 2) throw new IllegalArgumentException("Amount has more than 2 decimal places");
        return rupees.movePointRight(2).longValueExact();
    }

    public static BigDecimal toRupees(long paise) { return BigDecimal.valueOf(paise, 2); }

    public static String formatInr(long paise) {
        if (paise == Long.MIN_VALUE) throw new IllegalArgumentException("out of range");
        long abs = Math.abs(paise);
        return (paise < 0 ? "-" : "") + "₹" + groupIndian(Long.toString(abs / 100)) + "." + "%02d".formatted(abs % 100);
    }

    static String groupIndian(String digits) {
        if (digits.length() <= 3) return digits;
        String head = digits.substring(0, digits.length() - 3), last3 = digits.substring(digits.length() - 3);
        var out = new StringBuilder();
        int first = head.length() % 2;
        if (first > 0) out.append(head, 0, first);
        for (int i = first; i < head.length(); i += 2) {
            if (!out.isEmpty()) out.append(',');
            out.append(head, i, i + 2);
        }
        return out.append(',').append(last3).toString();
    }
}
```

```java
package com.payshield.common.money;

import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import org.springframework.stereotype.Component;

/** Exposed to Thymeleaf as ${@fmt.inr(paise)} / ${@fmt.dateTime(instant)}. Display zone is IST; storage stays UTC. */
@Component("fmt")
public class MoneyFormatter {
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final DateTimeFormatter DT = DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm 'IST'", Locale.ENGLISH);

    public String inr(long paise) { return Money.formatInr(paise); }
    public String dateTime(Instant instant) { return instant == null ? "—" : DT.format(instant.atZone(IST)); }
}
```

**Step 4: Run** → PASS (13 tests).

**Step 5: Commit** — `git add app/src && git commit -m "feat(common): exact INR money conversion and Indian grouping"`

### Task 1.2: Flyway V1 schema and constraint ITs

**Files:**
- Create: `app/src/main/resources/db/migration/V1__core_schema.sql`
- Create: `app/src/test/java/com/payshield/support/Fixtures.java`
- Test: `app/src/test/java/com/payshield/SchemaConstraintsIT.java`

**Step 1: Write `Fixtures` (SQL-level builders shared by all ITs)**

```java
package com.payshield.support;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Inserts rows directly so constraint/locking tests do not depend on services under test. */
public final class Fixtures {
    public record Graph(UUID customerId, UUID walletId, UUID intentId, UUID attemptId) {}
    private final JdbcClient jdbc;
    public Fixtures(JdbcClient jdbc) { this.jdbc = jdbc; }

    public UUID customer(String role) {
        var id = UUID.randomUUID();
        jdbc.sql("insert into customers(id,email,password_hash,role) values (?,?,?,?)")
            .params(id, id + "@payshield.test", "{noop}unused", role).update();
        return id;
    }

    public UUID wallet(UUID customerId, long balancePaise) {
        var id = UUID.randomUUID();
        jdbc.sql("insert into wallets(id,customer_id,balance_paise) values (?,?,?)").params(id, customerId, balancePaise).update();
        return id;
    }

    public UUID intent(UUID customerId, UUID walletId, long amountPaise, String status) {
        var id = UUID.randomUUID();
        jdbc.sql("""
            insert into topup_intents(id,customer_id,wallet_id,amount_paise,currency,idempotency_key,request_hash,status,expires_at)
            values (?,?,?,?,'INR',?,?,?,?)""")
            .params(id, customerId, walletId, amountPaise, id.toString(), "0".repeat(64), status,
                    java.sql.Timestamp.from(Instant.now().plus(15, ChronoUnit.MINUTES))).update();
        return id;
    }

    public UUID attempt(UUID intentId, UUID walletId, long amountPaise, String providerStatus, String walletStatus) {
        var id = UUID.randomUUID();
        jdbc.sql("""
            insert into payment_attempts(id,intent_id,wallet_id,amount_paise,currency,provider,provider_reference,idempotency_key,
                                         provider_status,wallet_status,recovery_status)
            values (?,?,?,?,'INR','simupi',?,?,?,?,'NONE')""")
            .params(id, intentId, walletId, amountPaise, "SIM-" + id.toString().substring(0, 8), "ps-" + id, providerStatus, walletStatus).update();
        return id;
    }

    public Graph succeededUncredited(long amountPaise) {
        var c = customer("CUSTOMER"); var w = wallet(c, 0); var i = intent(c, w, amountPaise, "PAYING");
        return new Graph(c, w, i, attempt(i, w, amountPaise, "SUCCEEDED", "NOT_CREDITED"));
    }

    public long balance(UUID walletId) {
        return jdbc.sql("select balance_paise from wallets where id = ?").param(walletId).query(Long.class).single();
    }

    public int entries(UUID attemptId, String type) {
        return jdbc.sql("select count(*) from wallet_entries where attempt_id = ? and entry_type = ?").params(attemptId, type).query(Integer.class).single();
    }
}
```

**Step 2: Write the failing IT**

```java
package com.payshield;

import static org.assertj.core.api.Assertions.*;

import com.payshield.support.*;
import java.util.UUID;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.*;
import org.springframework.jdbc.core.simple.JdbcClient;

@IntegrationTest
class SchemaConstraintsIT {
    @Autowired JdbcClient jdbc;
    Fixtures fx;

    @BeforeEach void setUp() { fx = new Fixtures(jdbc); }

    private void insertEntry(Fixtures.Graph g, String type) {
        jdbc.sql("insert into wallet_entries(id,wallet_id,attempt_id,entry_type,amount_paise,balance_after_paise) values (?,?,?,?,?,?)")
            .params(UUID.randomUUID(), g.walletId(), g.attemptId(), type, 50000, 50000).update();
    }

    @Test void walletEntryIsUniquePerAttemptAndType() {
        var g = fx.succeededUncredited(50000);
        insertEntry(g, "CREDIT");
        assertThatThrownBy(() -> insertEntry(g, "CREDIT")).isInstanceOf(DuplicateKeyException.class);
    }

    @Test void providerEventIsUniquePerProviderAndEventId() {
        String sql = "insert into provider_events(id,provider,event_id,event_type,payload_hash,processing_status) values (?,'simupi','evt_dup','payment.succeeded',?,'RECEIVED')";
        jdbc.sql(sql).params(UUID.randomUUID(), "a".repeat(64)).update();
        assertThatThrownBy(() -> jdbc.sql(sql).params(UUID.randomUUID(), "a".repeat(64)).update()).isInstanceOf(DuplicateKeyException.class);
    }

    @Test void onlyOneNonFailedAttemptPerIntent() {
        var c = fx.customer("CUSTOMER"); var w = fx.wallet(c, 0); var i = fx.intent(c, w, 50000, "PAYING");
        fx.attempt(i, w, 50000, "FAILED", "NOT_CREDITED");
        fx.attempt(i, w, 50000, "PENDING", "NOT_CREDITED");               // a FAILED sibling is allowed
        assertThatThrownBy(() -> fx.attempt(i, w, 50000, "UNKNOWN", "NOT_CREDITED")).isInstanceOf(DuplicateKeyException.class);
    }

    @Test void walletBalanceCannotGoNegative() {
        var w = fx.wallet(fx.customer("CUSTOMER"), 0);
        assertThatThrownBy(() -> jdbc.sql("update wallets set balance_paise = -1 where id = ?").param(w).update())
            .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test void auditEventsAndWalletEntriesAreAppendOnly() {
        var g = fx.succeededUncredited(50000);
        insertEntry(g, "CREDIT");
        assertThatThrownBy(() -> jdbc.sql("update wallet_entries set amount_paise = 1 where attempt_id = ?").param(g.attemptId()).update())
            .isInstanceOf(DataAccessException.class).hasMessageContaining("append-only");
        jdbc.sql("insert into audit_events(entity_type,entity_id,actor,action) values ('test',?,'system','X')").param(g.attemptId()).update();
        assertThatThrownBy(() -> jdbc.sql("delete from audit_events where entity_id = ?").param(g.attemptId()).update())
            .isInstanceOf(DataAccessException.class).hasMessageContaining("append-only");
    }

    @Test void oneOpenReconciliationCasePerAttempt() {
        var g = fx.succeededUncredited(50000);
        String sql = "insert into reconciliation_cases(id,attempt_id,reason,status,next_check_at) values (?,?,'CREDIT_PENDING','OPEN',now())";
        jdbc.sql(sql).params(UUID.randomUUID(), g.attemptId()).update();
        assertThatThrownBy(() -> jdbc.sql(sql).params(UUID.randomUUID(), g.attemptId()).update()).isInstanceOf(DuplicateKeyException.class);
    }
}
```

**Step 3: Run** — `.\mvnw.cmd -pl app -am verify '-Dtest=NONE' '-Dsurefire.failIfNoSpecifiedTests=false' '-Dit.test=SchemaConstraintsIT'` → FAIL (`relation "customers" does not exist`).

**Step 4: Write `V1__core_schema.sql`**

```sql
-- PayShield core schema. Money = BIGINT paise. Time = TIMESTAMPTZ (UTC). Enums = VARCHAR + CHECK.
CREATE TABLE customers (
    id            UUID PRIMARY KEY,
    email         VARCHAR(254) NOT NULL,
    password_hash VARCHAR(100) NOT NULL,
    role          VARCHAR(16)  NOT NULL CHECK (role IN ('CUSTOMER', 'ADMIN')),
    created_at    TIMESTAMPTZ  NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX uq_customers_email ON customers (lower(email));

CREATE TABLE wallets (
    id            UUID PRIMARY KEY,
    customer_id   UUID        NOT NULL UNIQUE REFERENCES customers (id),
    balance_paise BIGINT      NOT NULL DEFAULT 0 CHECK (balance_paise >= 0),
    version       BIGINT      NOT NULL DEFAULT 0,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE topup_intents (
    id              UUID PRIMARY KEY,
    customer_id     UUID        NOT NULL REFERENCES customers (id),
    wallet_id       UUID        NOT NULL REFERENCES wallets (id),
    amount_paise    BIGINT      NOT NULL CHECK (amount_paise > 0),
    currency        CHAR(3)     NOT NULL CHECK (currency = 'INR'),
    idempotency_key VARCHAR(64) NOT NULL,
    request_hash    CHAR(64)    NOT NULL,
    status          VARCHAR(16) NOT NULL CHECK (status IN ('OPEN', 'PAYING', 'CLOSED', 'EXPIRED')),
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    expires_at      TIMESTAMPTZ NOT NULL,
    version         BIGINT      NOT NULL DEFAULT 0,
    CONSTRAINT uq_topup_intents_customer_idem UNIQUE (customer_id, idempotency_key)
);
CREATE INDEX ix_topup_intents_customer_created ON topup_intents (customer_id, created_at DESC);
CREATE INDEX ix_topup_intents_open_expiry ON topup_intents (expires_at) WHERE status = 'OPEN';

CREATE TABLE risk_assessments (
    id                 UUID PRIMARY KEY,
    intent_id          UUID         NOT NULL REFERENCES topup_intents (id),
    features_json      JSONB        NOT NULL,
    score              SMALLINT     CHECK (score BETWEEN 0 AND 100),        -- NULL when UNKNOWN
    level              VARCHAR(12)  NOT NULL CHECK (level IN ('LOW', 'MEDIUM', 'HIGH', 'UNKNOWN')),
    hard_outage        BOOLEAN      NOT NULL,
    reason_codes       VARCHAR(512) NOT NULL DEFAULT '',
    model_version      VARCHAR(32)  NOT NULL,
    telemetry_complete BOOLEAN      NOT NULL,
    created_at         TIMESTAMPTZ  NOT NULL,
    expires_at         TIMESTAMPTZ  NOT NULL,
    acknowledged_at    TIMESTAMPTZ
);
CREATE INDEX ix_risk_assessments_intent ON risk_assessments (intent_id, created_at DESC);

CREATE TABLE payment_attempts (
    id                   UUID PRIMARY KEY,
    intent_id            UUID        NOT NULL REFERENCES topup_intents (id),
    wallet_id            UUID        NOT NULL REFERENCES wallets (id),
    risk_assessment_id   UUID        REFERENCES risk_assessments (id),
    amount_paise         BIGINT      NOT NULL CHECK (amount_paise > 0),
    currency             CHAR(3)     NOT NULL CHECK (currency = 'INR'),
    provider             VARCHAR(16) NOT NULL,
    provider_reference   VARCHAR(64),
    idempotency_key      VARCHAR(64) NOT NULL UNIQUE,
    provider_status      VARCHAR(16) NOT NULL CHECK (provider_status IN ('NOT_STARTED','INITIATED','PENDING','UNKNOWN','SUCCEEDED','FAILED')),
    wallet_status        VARCHAR(16) NOT NULL CHECK (wallet_status IN ('NOT_CREDITED','CREDITED','CREDIT_EXCEPTION','REVERSED')),
    recovery_status      VARCHAR(24) NOT NULL CHECK (recovery_status IN ('NONE','RECONCILIATION_PENDING','REFUND_PENDING','REFUNDED','REVERSED','ESCALATED')),
    initiation_outcome   VARCHAR(16) CHECK (initiation_outcome IN ('ACCEPTED','REJECTED','INDETERMINATE')),
    created_at           TIMESTAMPTZ NOT NULL DEFAULT now(),
    initiated_at         TIMESTAMPTZ,
    provider_verified_at TIMESTAMPTZ,
    updated_at           TIMESTAMPTZ NOT NULL DEFAULT now(),
    next_check_at        TIMESTAMPTZ,
    version              BIGINT      NOT NULL DEFAULT 0
);
CREATE UNIQUE INDEX uq_attempts_provider_ref ON payment_attempts (provider, provider_reference) WHERE provider_reference IS NOT NULL;
-- At most ONE non-failed attempt per intent: one active unresolved attempt AND no second payment after success.
CREATE UNIQUE INDEX uq_attempts_one_live_per_intent ON payment_attempts (intent_id) WHERE provider_status <> 'FAILED';
CREATE INDEX ix_attempts_due ON payment_attempts (next_check_at) WHERE next_check_at IS NOT NULL;
CREATE INDEX ix_attempts_intent ON payment_attempts (intent_id);
CREATE INDEX ix_attempts_initiated ON payment_attempts (initiated_at);

CREATE TABLE provider_events (
    id                 UUID PRIMARY KEY,
    provider           VARCHAR(16) NOT NULL,
    event_id           VARCHAR(64) NOT NULL,
    attempt_id         UUID        REFERENCES payment_attempts (id),
    event_type         VARCHAR(32) NOT NULL,
    occurred_at        TIMESTAMPTZ,
    received_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    payload_hash       CHAR(64)    NOT NULL,
    processing_status  VARCHAR(16) NOT NULL CHECK (processing_status IN ('RECEIVED','PROCESSED','IGNORED','QUARANTINED','FAILED')),
    processing_note    VARCHAR(64),
    CONSTRAINT uq_provider_events UNIQUE (provider, event_id)
);
CREATE INDEX ix_provider_events_attempt ON provider_events (attempt_id, received_at);

-- Deliveries that fail authentication. Kept OUT of provider_events so a forged event_id can never
-- pre-occupy (provider,event_id) and block the genuine event.
CREATE TABLE webhook_rejections (
    id           UUID PRIMARY KEY,
    provider     VARCHAR(16) NOT NULL,
    received_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    reason       VARCHAR(32) NOT NULL,
    payload_hash CHAR(64)    NOT NULL
);

CREATE TABLE wallet_entries (
    id                  UUID PRIMARY KEY,
    wallet_id           UUID        NOT NULL REFERENCES wallets (id),
    attempt_id          UUID        NOT NULL REFERENCES payment_attempts (id),
    entry_type          VARCHAR(16) NOT NULL CHECK (entry_type IN ('CREDIT', 'REVERSAL')),
    amount_paise        BIGINT      NOT NULL CHECK (amount_paise > 0),
    balance_after_paise BIGINT      NOT NULL CHECK (balance_after_paise >= 0),
    created_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uq_wallet_entries_attempt_type UNIQUE (attempt_id, entry_type)
);
CREATE INDEX ix_wallet_entries_wallet_created ON wallet_entries (wallet_id, created_at DESC, id);

CREATE TABLE reconciliation_cases (
    id            UUID PRIMARY KEY,
    attempt_id    UUID        NOT NULL REFERENCES payment_attempts (id),
    reason        VARCHAR(32) NOT NULL,
    status        VARCHAR(16) NOT NULL CHECK (status IN ('OPEN', 'ESCALATED', 'RESOLVED')),
    retry_count   INT         NOT NULL DEFAULT 0,
    next_check_at TIMESTAMPTZ NOT NULL,
    lease_owner   VARCHAR(64),
    lease_until   TIMESTAMPTZ,
    last_error    VARCHAR(128),
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    resolved_at   TIMESTAMPTZ,
    version       BIGINT      NOT NULL DEFAULT 0
);
CREATE UNIQUE INDEX uq_recon_one_open_per_attempt ON reconciliation_cases (attempt_id) WHERE status <> 'RESOLVED';
CREATE INDEX ix_recon_due ON reconciliation_cases (next_check_at) WHERE status <> 'RESOLVED';

CREATE TABLE audit_events (
    id             BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    entity_type    VARCHAR(32) NOT NULL,
    entity_id      UUID        NOT NULL,
    actor          VARCHAR(64) NOT NULL,    -- 'customer:<uuid>' | 'admin:<uuid>' | 'system' | 'provider:simupi' (never an email)
    action         VARCHAR(48) NOT NULL,
    occurred_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    correlation_id VARCHAR(64),
    details_json   JSONB       NOT NULL DEFAULT '{}'
);
CREATE INDEX ix_audit_entity ON audit_events (entity_type, entity_id, id);

CREATE FUNCTION forbid_mutation() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION '% is append-only', TG_TABLE_NAME;
END $$;
CREATE TRIGGER trg_audit_events_append_only BEFORE UPDATE OR DELETE ON audit_events
    FOR EACH ROW EXECUTE FUNCTION forbid_mutation();
CREATE TRIGGER trg_wallet_entries_append_only BEFORE UPDATE OR DELETE ON wallet_entries
    FOR EACH ROW EXECUTE FUNCTION forbid_mutation();
```

**Step 5: Run** → PASS (6 tests). Also `.\mvnw.cmd -pl app -am verify '-Dtest=NONE' '-Dsurefire.failIfNoSpecifiedTests=false' '-Dit.test=PostgresSmokeIT'` still PASS.

**Step 6: Commit** — `git add app/src && git commit -m "feat(db): V1 schema with double-credit, dedupe, one-live-attempt and append-only guards"`

> **Rule from here on:** never edit `V1__core_schema.sql` after it is committed. Schema changes go in `V2__...`, `V3__...`.

### Task 1.3: UI foundation — fonts, tokens, base CSS, layout fragments

Apply `frontend-design` and `ui-ux-pro-max`. Tokens come from D5 in `docs/decisions.md`.

**Files:**
- Create: `app/src/main/resources/static/fonts/{InterVariable.woff2,JetBrainsMono-Regular.woff2,JetBrainsMono-Medium.woff2,Inter-LICENSE.txt,JetBrainsMono-OFL.txt}`
- Create: `app/src/main/resources/static/css/tokens.css`, `app/src/main/resources/static/css/app.css`
- Create: `app/src/main/resources/templates/fragments/layout.html`, `app/src/main/resources/templates/fragments/components.html`
- Create: `app/src/main/resources/static/js/api.js`, `app/src/main/resources/static/js/money.js`, `app/src/main/resources/static/js/app.js`

**Step 1: Fetch fonts (OFL-licensed; self-hosted, no CDN at runtime)**

```powershell
$f = "$env:TEMP\payshield-fonts"; New-Item -ItemType Directory -Force $f | Out-Null
Invoke-WebRequest https://github.com/rsms/inter/releases/download/v4.1/Inter-4.1.zip -OutFile "$f\inter.zip" -UseBasicParsing
Invoke-WebRequest https://github.com/JetBrains/JetBrainsMono/releases/download/v2.304/JetBrainsMono-2.304.zip -OutFile "$f\jbm.zip" -UseBasicParsing
Expand-Archive "$f\inter.zip" "$f\inter" -Force; Expand-Archive "$f\jbm.zip" "$f\jbm" -Force
$dst = 'app\src\main\resources\static\fonts'; New-Item -ItemType Directory -Force $dst | Out-Null
Copy-Item (Get-ChildItem "$f\inter" -Recurse -Filter InterVariable.woff2 | Select-Object -First 1).FullName $dst
Copy-Item (Get-ChildItem "$f\inter" -Recurse -Filter LICENSE.txt | Select-Object -First 1).FullName "$dst\Inter-LICENSE.txt"
'JetBrainsMono-Regular.woff2','JetBrainsMono-Medium.woff2' | ForEach-Object { Copy-Item (Get-ChildItem "$f\jbm" -Recurse -Filter $_ | Select-Object -First 1).FullName $dst }
Copy-Item (Get-ChildItem "$f\jbm" -Recurse -Filter OFL.txt | Select-Object -First 1).FullName "$dst\JetBrainsMono-OFL.txt"
Get-ChildItem $dst | Select-Object Name, Length
```

Expected: five files, each woff2 file > 30 KB.

**Step 2: Write `static/css/tokens.css`** (single source of truth for colour, type, space, shape and motion)

```css
/* PayShield "Ledger Indigo" tokens. Contrast verified 2026-11-27 (see docs/decisions.md D5). */
@font-face { font-family: "Inter"; src: url("/fonts/InterVariable.woff2") format("woff2"); font-weight: 100 900; font-display: swap; }
@font-face { font-family: "JetBrains Mono"; src: url("/fonts/JetBrainsMono-Regular.woff2") format("woff2"); font-weight: 400; font-display: swap; }
@font-face { font-family: "JetBrains Mono"; src: url("/fonts/JetBrainsMono-Medium.woff2") format("woff2"); font-weight: 500; font-display: swap; }

:root {
  --ps-primary: #4338CA; --ps-primary-hover: #3730A3; --ps-primary-tint: #EEF2FF; --ps-primary-rgb: 67, 56, 202;
  --ps-ink: #0F172A; --ps-ink-secondary: #475569; --ps-ink-muted: #64748B;
  --ps-surface: #FFFFFF; --ps-canvas: #F8FAFC;
  --ps-divider: #E2E8F0;          /* decorative only */
  --ps-border-input: #7C8AA0;     /* form controls: 3.5:1 non-text contrast */
  --ps-focus-ring: 0 0 0 3px rgb(67 56 202 / .35);

  --ps-success: #047857; --ps-success-bg: #ECFDF5;
  --ps-warning: #B45309; --ps-warning-bg: #FFFBEB;
  --ps-danger:  #B91C1C; --ps-danger-bg:  #FEF2F2;
  --ps-pending: #0369A1; --ps-pending-bg: #F0F9FF;
  --ps-unknown: #475569; --ps-unknown-bg: #F1F5F9;

  --ps-font-sans: "Inter", system-ui, -apple-system, "Segoe UI", Roboto, sans-serif;
  --ps-font-mono: "JetBrains Mono", ui-monospace, Consolas, monospace;
  --ps-text-xs: 12px; --ps-text-sm: 14px; --ps-text-md: 16px; --ps-text-lg: 20px; --ps-text-xl: 24px; --ps-text-2xl: 32px;
  --ps-leading: 1.5;

  --ps-space-1: 4px; --ps-space-2: 8px; --ps-space-3: 12px; --ps-space-4: 16px;
  --ps-space-6: 24px; --ps-space-8: 32px; --ps-space-12: 48px;

  --ps-radius-input: 8px; --ps-radius-card: 12px; --ps-radius-pill: 999px;
  --ps-shadow-sm: 0 1px 2px rgb(15 23 42 / .06), 0 1px 3px rgb(15 23 42 / .08);
  --ps-duration: 150ms; --ps-ease: cubic-bezier(.2, 0, 0, 1);

  --ps-customer-col: 480px; --ps-admin-sidebar: 240px; --ps-admin-container: 1200px;
  --ps-touch: 44px;
}
@media (prefers-reduced-motion: reduce) { :root { --ps-duration: 0ms; } }
```

**Step 3: Write `static/css/app.css`** (maps the tokens onto Bootstrap and defines the PayShield components)

```css
/* ---------- Bootstrap bridge ---------- */
:root {
  --bs-body-font-family: var(--ps-font-sans);
  --bs-body-font-size: var(--ps-text-md);
  --bs-body-line-height: var(--ps-leading);
  --bs-body-color: var(--ps-ink);
  --bs-body-bg: var(--ps-canvas);
  --bs-secondary-color: var(--ps-ink-secondary);
  --bs-border-color: var(--ps-divider);
  --bs-border-radius: var(--ps-radius-input);
  --bs-primary: var(--ps-primary);
  --bs-primary-rgb: var(--ps-primary-rgb);
  --bs-link-color-rgb: var(--ps-primary-rgb);
  --bs-link-hover-color-rgb: 55, 48, 163;
  --bs-focus-ring-color: rgb(67 56 202 / .35);
}
body { background: var(--ps-canvas); -webkit-font-smoothing: antialiased; }
h1, h2, h3 { color: var(--ps-ink); font-weight: 600; letter-spacing: -0.01em; }
h1 { font-size: var(--ps-text-xl); } h2 { font-size: var(--ps-text-lg); } h3 { font-size: var(--ps-text-md); }
.text-secondary { color: var(--ps-ink-secondary) !important; }
.text-muted { color: var(--ps-ink-muted) !important; }
:focus-visible { outline: none; box-shadow: var(--ps-focus-ring); border-radius: 4px; }

.btn { min-height: var(--ps-touch); font-weight: 500; border-radius: var(--ps-radius-input);
  transition: background-color var(--ps-duration) var(--ps-ease), box-shadow var(--ps-duration) var(--ps-ease); }
.btn-sm { min-height: 36px; }
.btn-primary {
  --bs-btn-bg: var(--ps-primary); --bs-btn-border-color: var(--ps-primary);
  --bs-btn-hover-bg: var(--ps-primary-hover); --bs-btn-hover-border-color: var(--ps-primary-hover);
  --bs-btn-active-bg: var(--ps-primary-hover); --bs-btn-active-border-color: var(--ps-primary-hover);
  --bs-btn-disabled-bg: var(--ps-primary); --bs-btn-disabled-border-color: var(--ps-primary);
  --bs-btn-focus-shadow-rgb: var(--ps-primary-rgb);
}
.btn-outline-secondary { --bs-btn-color: var(--ps-ink); --bs-btn-border-color: var(--ps-border-input);
  --bs-btn-hover-bg: var(--ps-unknown-bg); --bs-btn-hover-color: var(--ps-ink); --bs-btn-hover-border-color: var(--ps-ink-secondary); }
.form-control, .form-select { border-color: var(--ps-border-input); min-height: var(--ps-touch); }
.form-control:focus, .form-select:focus { border-color: var(--ps-primary); box-shadow: var(--ps-focus-ring); }
.input-group-text { background: var(--ps-canvas); border-color: var(--ps-border-input); color: var(--ps-ink-secondary); }
.form-check-input { border-color: var(--ps-border-input); width: 1.25em; height: 1.25em; }
.form-check-input:checked { background-color: var(--ps-primary); border-color: var(--ps-primary); }

/* ---------- Shells ---------- */
.ps-skip-link { position: absolute; left: -9999px; }
.ps-skip-link:focus { left: var(--ps-space-4); top: var(--ps-space-2); z-index: 1000; background: var(--ps-surface); padding: var(--ps-space-2) var(--ps-space-4); }
.ps-topbar { background: var(--ps-surface); border-bottom: 1px solid var(--ps-divider); }
.ps-topbar-inner { display: flex; align-items: center; justify-content: space-between; gap: var(--ps-space-4);
  padding: var(--ps-space-3) var(--ps-space-4); margin-inline: auto; }
.ps-brand { display: inline-flex; align-items: center; gap: var(--ps-space-2); font-weight: 600; color: var(--ps-ink); text-decoration: none; }
.ps-brand .bi { color: var(--ps-primary); font-size: 1.25rem; }
.shell-customer .ps-topbar-inner, .shell-customer main { max-width: var(--ps-customer-col); }
.shell-customer main { margin-inline: auto; padding: var(--ps-space-4); }
.shell-admin .ps-topbar-inner { max-width: none; }
.ps-admin-grid { display: block; }
.ps-admin-nav { background: var(--ps-surface); border-right: 1px solid var(--ps-divider); padding: var(--ps-space-4); }
.ps-admin-nav a { display: flex; align-items: center; gap: var(--ps-space-2); min-height: var(--ps-touch); padding-inline: var(--ps-space-3);
  border-radius: var(--ps-radius-input); color: var(--ps-ink-secondary); text-decoration: none; }
.ps-admin-nav a[aria-current="page"] { background: var(--ps-primary-tint); color: var(--ps-primary); font-weight: 600; }
.shell-admin main { padding: var(--ps-space-6) var(--ps-space-4); max-width: var(--ps-admin-container); }
@media (min-width: 992px) {
  .ps-admin-grid { display: grid; grid-template-columns: var(--ps-admin-sidebar) 1fr; min-height: calc(100vh - 61px); }
  .ps-admin-nav-toggle { display: none; }
}
@media (max-width: 991.98px) { .ps-admin-nav.offcanvas-lg { border-right: 0; } }

/* ---------- Layout primitives ---------- */
.ps-stack { display: flex; flex-direction: column; gap: var(--ps-space-4); }
.ps-row { display: flex; align-items: center; justify-content: space-between; gap: var(--ps-space-3); }
.ps-card { background: var(--ps-surface); border: 1px solid var(--ps-divider); border-radius: var(--ps-radius-card);
  box-shadow: var(--ps-shadow-sm); padding: var(--ps-space-6); }
.ps-card-title { font-size: var(--ps-text-md); font-weight: 600; margin: 0 0 var(--ps-space-4); }
.ps-eyebrow { font-size: var(--ps-text-sm); color: var(--ps-ink-secondary); margin: 0; }
.ps-divider { border: 0; border-top: 1px solid var(--ps-divider); margin: var(--ps-space-4) 0; }

/* ---------- Money & references ---------- */
.ps-amount { font-weight: 600; font-variant-numeric: tabular-nums; }
.ps-balance { font-size: var(--ps-text-2xl); line-height: 1.2; margin: var(--ps-space-1) 0 0; }
.ps-ref { font-family: var(--ps-font-mono); font-size: 13px; color: var(--ps-ink-secondary); word-break: break-all; }
.ps-copy { border: 0; background: none; color: var(--ps-ink-muted); min-width: var(--ps-touch); min-height: var(--ps-touch); }
.ps-copy:hover { color: var(--ps-primary); }

/* ---------- Status pills ---------- */
.ps-pill { display: inline-flex; align-items: center; gap: 6px; padding: 2px 10px; border-radius: var(--ps-radius-pill);
  font-size: var(--ps-text-xs); font-weight: 600; line-height: 20px; border: 1px solid transparent; white-space: nowrap; }
.ps-pill .bi { font-size: 12px; }
.ps-pill--success { color: var(--ps-success); background: var(--ps-success-bg); border-color: rgb(4 120 87 / .2); }
.ps-pill--warning { color: var(--ps-warning); background: var(--ps-warning-bg); border-color: rgb(180 83 9 / .2); }
.ps-pill--danger  { color: var(--ps-danger);  background: var(--ps-danger-bg);  border-color: rgb(185 28 28 / .2); }
.ps-pill--pending { color: var(--ps-pending); background: var(--ps-pending-bg); border-color: rgb(3 105 161 / .2); }
.ps-pill--unknown { color: var(--ps-unknown); background: var(--ps-unknown-bg); border: 1px dashed var(--ps-unknown); }
.ps-pill--neutral { color: var(--ps-ink-secondary); background: var(--ps-canvas); border-color: var(--ps-divider); }

/* ---------- Banners ---------- */
.ps-banner { display: flex; gap: var(--ps-space-3); padding: var(--ps-space-4); border-radius: var(--ps-radius-card); border: 1px solid; }
.ps-banner .bi { font-size: 1.25rem; line-height: 1.2; }
.ps-banner--danger  { color: var(--ps-danger);  background: var(--ps-danger-bg);  border-color: rgb(185 28 28 / .25); }
.ps-banner--warning { color: var(--ps-warning); background: var(--ps-warning-bg); border-color: rgb(180 83 9 / .25); }
.ps-banner--pending { color: var(--ps-pending); background: var(--ps-pending-bg); border-color: rgb(3 105 161 / .25); }
.ps-banner--unknown { color: var(--ps-unknown); background: var(--ps-unknown-bg); border: 1px dashed var(--ps-unknown); }
.ps-banner p { margin: 0; color: var(--ps-ink); }

/* ---------- Risk card ---------- */
.ps-risk { border-top: 4px solid var(--ps-risk-accent, var(--ps-divider)); }
.ps-risk[data-level="LOW"]     { --ps-risk-accent: var(--ps-success); }
.ps-risk[data-level="MEDIUM"]  { --ps-risk-accent: var(--ps-warning); }
.ps-risk[data-level="HIGH"]    { --ps-risk-accent: var(--ps-danger); }
.ps-risk[data-level="UNKNOWN"] { --ps-risk-accent: var(--ps-unknown); }
.ps-meter { height: 8px; border-radius: var(--ps-radius-pill); background: var(--ps-unknown-bg); overflow: hidden; }
.ps-meter > span { display: block; height: 100%; width: calc(var(--ps-meter-value, 0) * 1%); background: var(--ps-risk-accent);
  transition: width var(--ps-duration) var(--ps-ease); }
.ps-signal-list { list-style: none; padding: 0; margin: 0; display: grid; gap: var(--ps-space-2); }
.ps-signal-list li { display: flex; justify-content: space-between; gap: var(--ps-space-3); font-size: var(--ps-text-sm); }
.ps-countdown { font-size: var(--ps-text-sm); color: var(--ps-ink-secondary); font-variant-numeric: tabular-nums; }

/* ---------- Lists, timeline, tables ---------- */
.ps-list { list-style: none; padding: 0; margin: 0; }
.ps-list-item { display: flex; justify-content: space-between; align-items: center; gap: var(--ps-space-3);
  padding: var(--ps-space-3) 0; border-bottom: 1px solid var(--ps-divider); color: inherit; text-decoration: none; min-height: var(--ps-touch); }
.ps-list li:last-child .ps-list-item { border-bottom: 0; }
.ps-list-item small { display: block; color: var(--ps-ink-muted); font-size: var(--ps-text-xs); }
.ps-timeline { list-style: none; margin: 0; padding: 0 0 0 var(--ps-space-6); position: relative; }
.ps-timeline::before { content: ""; position: absolute; left: 7px; top: 4px; bottom: 4px; width: 2px; background: var(--ps-divider); }
.ps-timeline li { position: relative; padding-bottom: var(--ps-space-4); }
.ps-timeline li::before { content: ""; position: absolute; left: calc(-1 * var(--ps-space-6) + 2px); top: 6px; width: 12px; height: 12px;
  border-radius: 50%; background: var(--ps-surface); border: 2px solid var(--ps-primary); }
.ps-timeline time { display: block; font-size: var(--ps-text-xs); color: var(--ps-ink-muted); }
.ps-table { --bs-table-bg: var(--ps-surface); font-size: var(--ps-text-sm); }
.ps-table thead th { position: sticky; top: 0; background: var(--ps-canvas); color: var(--ps-ink-secondary); font-weight: 600;
  font-size: var(--ps-text-xs); text-transform: uppercase; letter-spacing: .04em; border-bottom: 1px solid var(--ps-divider); }
.ps-table td { vertical-align: middle; }

/* ---------- Feedback states ---------- */
.ps-empty { text-align: center; color: var(--ps-ink-secondary); padding: var(--ps-space-8) var(--ps-space-4); }
.ps-empty .bi { display: block; font-size: 2rem; color: var(--ps-ink-muted); margin-bottom: var(--ps-space-2); }
.ps-skeleton { background: linear-gradient(90deg, var(--ps-unknown-bg) 25%, var(--ps-canvas) 50%, var(--ps-unknown-bg) 75%);
  background-size: 200% 100%; animation: ps-shimmer 1.2s linear infinite; border-radius: var(--ps-radius-input); min-height: 16px; }
@keyframes ps-shimmer { to { background-position: -200% 0; } }
@media (prefers-reduced-motion: reduce) { .ps-skeleton { animation: none; } }
.ps-chips { display: flex; flex-wrap: wrap; gap: var(--ps-space-2); margin: var(--ps-space-3) 0; }
.ps-chips .btn { min-height: 36px; border-radius: var(--ps-radius-pill); }
[hidden] { display: none !important; }
```

**Step 4: Write `templates/fragments/layout.html`** (native Thymeleaf fragment layout; no layout dialect)

```html
<!DOCTYPE html>
<html lang="en" xmlns:th="http://www.thymeleaf.org" th:fragment="page(title, main, shell)">
<head>
  <meta charset="utf-8">
  <meta name="viewport" content="width=device-width, initial-scale=1">
  <meta name="_csrf" th:if="${_csrf}" th:content="${_csrf.token}">
  <meta name="_csrf_header" th:if="${_csrf}" th:content="${_csrf.headerName}">
  <title th:text="${title} + ' · PayShield'">PayShield</title>
  <link rel="icon" th:href="@{/img/favicon.svg}" type="image/svg+xml">
  <link rel="preload" th:href="@{/fonts/InterVariable.woff2}" as="font" type="font/woff2" crossorigin>
  <link rel="stylesheet" th:href="@{/webjars/bootstrap/css/bootstrap.min.css}">
  <link rel="stylesheet" th:href="@{/webjars/bootstrap-icons/font/bootstrap-icons.min.css}">
  <link rel="stylesheet" th:href="@{/css/tokens.css}">
  <link rel="stylesheet" th:href="@{/css/app.css}">
  <script defer th:src="@{/webjars/bootstrap/js/bootstrap.bundle.min.js}"></script>
  <script type="module" th:src="@{/js/app.js}"></script>
</head>
<body th:class="'shell-' + ${shell}">
  <a class="ps-skip-link" href="#main">Skip to content</a>
  <header class="ps-topbar">
    <div class="ps-topbar-inner">
      <button th:if="${shell == 'admin'}" class="btn btn-sm btn-outline-secondary ps-admin-nav-toggle" type="button"
              data-bs-toggle="offcanvas" data-bs-target="#admin-nav" aria-controls="admin-nav" aria-label="Open navigation">
        <i class="bi bi-list" aria-hidden="true"></i></button>
      <a class="ps-brand" th:href="@{/}"><i class="bi bi-shield-check" aria-hidden="true"></i><span>PayShield</span></a>
      <form th:if="${currentUser != null}" th:action="@{/logout}" method="post" class="d-flex align-items-center gap-2">
        <span class="ps-pill ps-pill--neutral" th:text="${currentUser.roleLabel}">Customer</span>
        <button class="btn btn-sm btn-outline-secondary" type="submit">Sign out</button>
      </form>
    </div>
  </header>
  <div th:if="${shell == 'admin'}" class="ps-admin-grid">
    <nav id="admin-nav" class="ps-admin-nav offcanvas-lg offcanvas-start" tabindex="-1" aria-label="Admin">
      <a th:href="@{/admin/reconciliation}" aria-current="page"><i class="bi bi-arrow-repeat" aria-hidden="true"></i>Reconciliation</a>
    </nav>
    <main id="main" th:replace="${main}">admin content</main>
  </div>
  <main th:unless="${shell == 'admin'}" id="main" th:replace="${main}">content</main>
</body>
</html>
```

**Step 5: Write `templates/fragments/components.html`**

```html
<!DOCTYPE html>
<html lang="en" xmlns:th="http://www.thymeleaf.org">
<body>
<!-- Customer-facing status pill. `view` is a CustomerView (Task 1.6). -->
<span th:fragment="statusPill(view)" class="ps-pill" th:classappend="'ps-pill--' + ${view.tone}" data-testid="status-pill">
  <i class="bi" th:classappend="${view.icon}" aria-hidden="true"></i><span th:text="${view.label}">Status</span>
</span>

<!-- Provider reference with copy button (copy handled by app.js via data-copy). -->
<span th:fragment="ref(value)" class="d-inline-flex align-items-center">
  <span class="ps-ref" th:text="${value}">SIM-REF</span>
  <button type="button" class="ps-copy" th:attr="data-copy=${value}" aria-label="Copy reference"><i class="bi bi-copy" aria-hidden="true"></i></button>
</span>

<!-- Empty state -->
<div th:fragment="empty(icon, text)" class="ps-empty">
  <i class="bi" th:classappend="${icon}" aria-hidden="true"></i><p class="mb-0" th:text="${text}">Nothing here yet.</p>
</div>
</body>
</html>
```

**Step 6: Write the shared JS**

```js
// static/js/api.js — fetch wrapper: CSRF, Idempotency-Key, ProblemDetail errors.
const csrfToken = document.querySelector('meta[name="_csrf"]')?.content;
const csrfHeader = document.querySelector('meta[name="_csrf_header"]')?.content;

export class ApiError extends Error {
  constructor(status, problem) {
    super(problem?.detail ?? `Request failed (${status})`);
    this.status = status;
    this.code = problem?.code ?? 'INTERNAL';
    this.problem = problem;
  }
}

export const newIdempotencyKey = () => crypto.randomUUID();

export async function api(path, { method = 'GET', body, idempotencyKey, signal } = {}) {
  const headers = { Accept: 'application/json' };
  if (body !== undefined) headers['Content-Type'] = 'application/json';
  if (method !== 'GET' && csrfToken && csrfHeader) headers[csrfHeader] = csrfToken;
  if (idempotencyKey) headers['Idempotency-Key'] = idempotencyKey;
  const res = await fetch(path, {
    method, headers, signal, credentials: 'same-origin',
    body: body === undefined ? undefined : JSON.stringify(body),
  });
  if (res.status === 401) { location.assign('/login?expired'); throw new ApiError(401); }
  const data = res.status === 204 ? null : await res.json().catch(() => null);
  if (!res.ok) throw new ApiError(res.status, data);
  return data;
}
```

```js
// static/js/money.js — rupee string → integer paise WITHOUT floating point. Server re-validates.
export function rupeesToPaise(input) {
  const m = /^(\d{1,7})(?:\.(\d{1,2}))?$/.exec(String(input).trim());
  if (!m) return null;
  return Number(m[1]) * 100 + Number((m[2] ?? '').padEnd(2, '0'));
}
```

```js
// static/js/app.js — global behaviours shared by every page.
document.addEventListener('click', async (e) => {
  const btn = e.target.closest('[data-copy]');
  if (!btn) return;
  try {
    await navigator.clipboard.writeText(btn.dataset.copy);
    btn.setAttribute('aria-label', 'Copied');
    btn.querySelector('.bi')?.classList.replace('bi-copy', 'bi-check2');
    setTimeout(() => btn.querySelector('.bi')?.classList.replace('bi-check2', 'bi-copy'), 1500);
  } catch { /* clipboard unavailable: leave the reference visible for manual copy */ }
});
```

Also create `static/img/favicon.svg`:

```svg
<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 16 16"><path fill="#4338CA" d="M8 0 1.5 2.5v5C1.5 11.6 4.3 15 8 16c3.7-1 6.5-4.4 6.5-8.5v-5z"/><path fill="#fff" d="m7 10.6-2.3-2.3 1-1L7 8.6l3.3-3.3 1 1z"/></svg>
```

**Step 7: Verify static assets compile into the jar**

Run: `.\mvnw.cmd -pl app -am -q package '-DskipTests'` then `jar tf app\target\app-0.1.0-SNAPSHOT.jar | Select-String 'static/(css|fonts|js)'`
Expected: tokens.css, app.css, both JS modules and the three woff2 files are listed. (Rendering tests arrive with the first page in Task 1.4.)

**Step 8: Commit** — `git add app/src/main/resources && git commit -m "feat(ui): Ledger Indigo tokens, self-hosted fonts, base layout and components"`

### Task 1.4: Identity, Spring Security, login page, demo seeding

**Files:**
- Create: `app/src/main/java/com/payshield/identity/{Role.java,Customer.java,CustomerRepository.java,CustomerPrincipal.java,CustomerUserDetailsService.java,CustomerRegistration.java,DemoDataSeeder.java}`
- Create: `app/src/main/java/com/payshield/wallet/{Wallet.java,WalletRepository.java}` (entity only; behaviour in Task 1.5)
- Create: `app/src/main/java/com/payshield/config/SecurityConfig.java`
- Create: `app/src/main/java/com/payshield/web/{HomeController.java,LoginController.java,CurrentUserAdvice.java}`
- Create: `app/src/main/resources/templates/login.html`
- Create: `app/src/test/java/com/payshield/support/TestUsers.java`
- Test: `app/src/test/java/com/payshield/identity/SecurityIT.java`

**Step 1: Write the failing IT**

```java
package com.payshield.identity;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.payshield.support.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MockMvc;

@IntegrationTest
class SecurityIT {
    @Autowired MockMvc mvc;

    @Test void anonymousPageRedirectsToLogin() throws Exception {
        mvc.perform(get("/wallet")).andExpect(status().is3xxRedirection()).andExpect(redirectedUrlPattern("**/login"));
    }
    @Test void anonymousApiGets401NotRedirect() throws Exception {
        mvc.perform(get("/api/v1/wallet")).andExpect(status().isUnauthorized());
    }
    @Test void loginPageRendersWithCsrf() throws Exception {
        mvc.perform(get("/login")).andExpect(status().isOk())
           .andExpect(content().string(org.hamcrest.Matchers.containsString("name=\"_csrf\"")));
    }
    @Test void customerCannotReachAdmin() throws Exception {
        mvc.perform(get("/admin/reconciliation").with(user(TestUsers.customer()))).andExpect(status().isForbidden());
    }
    @Test void adminCannotReachCustomerWallet() throws Exception {
        mvc.perform(get("/api/v1/wallet").with(user(TestUsers.admin()))).andExpect(status().isForbidden());
    }
    @Test void apiPostWithoutCsrfIsRejected() throws Exception {
        mvc.perform(post("/api/v1/topups").with(user(TestUsers.customer()))).andExpect(status().isForbidden());
    }
    @Test void securityHeadersPresent() throws Exception {
        mvc.perform(get("/login")).andExpect(header().string("Content-Security-Policy", org.hamcrest.Matchers.containsString("script-src 'self'")))
           .andExpect(header().string("X-Frame-Options", "DENY"));
    }
}
```

```java
package com.payshield.support;

import com.payshield.identity.*;
import java.util.UUID;

public final class TestUsers {
    private TestUsers() {}
    public static CustomerPrincipal customer() { return customer(UUID.randomUUID()); }
    public static CustomerPrincipal customer(UUID id) { return new CustomerPrincipal(id, "{noop}x", Role.CUSTOMER); }
    public static CustomerPrincipal admin() { return new CustomerPrincipal(UUID.randomUUID(), "{noop}x", Role.ADMIN); }
}
```

**Step 2: Run** → FAIL (compile errors: `CustomerPrincipal`, `Role` missing).

**Step 3: Implement identity**

```java
package com.payshield.identity;
public enum Role { CUSTOMER, ADMIN }
```

```java
package com.payshield.identity;

import jakarta.persistence.*;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "customers")
public class Customer {
    @Id private UUID id;
    @Column(nullable = false) private String email;
    @Column(name = "password_hash", nullable = false) private String passwordHash;
    @Enumerated(EnumType.STRING) @Column(nullable = false) private Role role;
    @Column(name = "created_at", nullable = false, updatable = false) private Instant createdAt;

    protected Customer() {}
    public Customer(UUID id, String email, String passwordHash, Role role, Instant createdAt) {
        this.id = id; this.email = email; this.passwordHash = passwordHash; this.role = role; this.createdAt = createdAt;
    }
    public UUID getId() { return id; }
    public String getEmail() { return email; }
    public String getPasswordHash() { return passwordHash; }
    public Role getRole() { return role; }
}
```

```java
package com.payshield.identity;

import java.util.*;
import org.springframework.data.jpa.repository.*;

public interface CustomerRepository extends JpaRepository<Customer, UUID> {
    @Query("select c from Customer c where lower(c.email) = lower(:email)")
    Optional<Customer> findByEmailIgnoreCase(String email);
}
```

```java
package com.payshield.identity;

import java.util.*;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.UserDetails;

/** The authenticated principal. Carries the id only (no email) so ownership checks never touch PII. */
public record CustomerPrincipal(UUID id, String passwordHash, Role role) implements UserDetails {
    @Override public Collection<? extends GrantedAuthority> getAuthorities() { return List.of(new SimpleGrantedAuthority("ROLE_" + role)); }
    @Override public String getPassword() { return passwordHash; }
    @Override public String getUsername() { return id.toString(); }
    public String roleLabel() { return role == Role.ADMIN ? "Admin" : "Customer"; }
}
```

```java
package com.payshield.identity;

import org.springframework.security.core.userdetails.*;
import org.springframework.stereotype.Service;

@Service
class CustomerUserDetailsService implements UserDetailsService {
    private final CustomerRepository customers;
    CustomerUserDetailsService(CustomerRepository customers) { this.customers = customers; }

    @Override
    public UserDetails loadUserByUsername(String email) {
        return customers.findByEmailIgnoreCase(email)
            .map(c -> new CustomerPrincipal(c.getId(), c.getPasswordHash(), c.getRole()))
            .orElseThrow(() -> new UsernameNotFoundException("bad credentials"));   // never echo the email
    }
}
```

```java
package com.payshield.wallet;

import jakarta.persistence.*;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "wallets")
public class Wallet {
    @Id private UUID id;
    @Column(name = "customer_id", nullable = false, updatable = false) private UUID customerId;
    @Column(name = "balance_paise", nullable = false) private long balancePaise;
    @Version private long version;
    @Column(name = "created_at", nullable = false, updatable = false) private Instant createdAt;

    protected Wallet() {}
    public Wallet(UUID id, UUID customerId, Instant createdAt) { this.id = id; this.customerId = customerId; this.createdAt = createdAt; }

    /** @return balance after credit. Caller must hold the PESSIMISTIC_WRITE lock. */
    public long credit(long amountPaise) { balancePaise = Math.addExact(balancePaise, amountPaise); return balancePaise; }
    /** @return balance after debit; throws if it would go negative (DB CHECK is the backstop). */
    public long debit(long amountPaise) {
        if (amountPaise > balancePaise) throw new InsufficientBalanceException();
        balancePaise -= amountPaise; return balancePaise;
    }
    public UUID getId() { return id; }
    public UUID getCustomerId() { return customerId; }
    public long getBalancePaise() { return balancePaise; }

    public static class InsufficientBalanceException extends RuntimeException {}
}
```

```java
package com.payshield.wallet;

import jakarta.persistence.LockModeType;
import java.util.*;
import org.springframework.data.jpa.repository.*;

public interface WalletRepository extends JpaRepository<Wallet, UUID> {
    Optional<Wallet> findByCustomerId(UUID customerId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select w from Wallet w where w.id = :id")
    Optional<Wallet> findByIdForUpdate(UUID id);
}
```

```java
package com.payshield.identity;

import com.payshield.wallet.*;
import java.time.Clock;
import java.util.UUID;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class CustomerRegistration {
    private final CustomerRepository customers; private final WalletRepository wallets;
    private final PasswordEncoder encoder; private final Clock clock;

    CustomerRegistration(CustomerRepository customers, WalletRepository wallets, PasswordEncoder encoder, Clock clock) {
        this.customers = customers; this.wallets = wallets; this.encoder = encoder; this.clock = clock;
    }

    @Transactional
    public UUID register(String email, String rawPassword, Role role) {
        var now = clock.instant();
        var c = customers.save(new Customer(UUID.randomUUID(), email.trim().toLowerCase(), encoder.encode(rawPassword), role, now));
        if (role == Role.CUSTOMER) wallets.save(new Wallet(UUID.randomUUID(), c.getId(), now));
        return c.getId();
    }
}
```

```java
package com.payshield.identity;

import org.slf4j.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.*;

/** Seeds demo users from env vars. Profile `demo` only; refuses blank passwords. Logs no credentials. */
@Configuration
@Profile("demo")
class DemoDataSeeder {
    private static final Logger log = LoggerFactory.getLogger(DemoDataSeeder.class);

    @Bean
    ApplicationRunner seedDemoUsers(CustomerRegistration registration, CustomerRepository customers,
                                    @Value("${PAYSHIELD_DEMO_CUSTOMER_PASSWORD:}") String customerPw,
                                    @Value("${PAYSHIELD_DEMO_ADMIN_PASSWORD:}") String adminPw) {
        return args -> {
            if (customerPw.isBlank() || adminPw.isBlank()) throw new IllegalStateException("Demo passwords must be set via env (see .env.example)");
            if (customers.findByEmailIgnoreCase("customer@payshield.test").isEmpty()) registration.register("customer@payshield.test", customerPw, Role.CUSTOMER);
            if (customers.findByEmailIgnoreCase("admin@payshield.test").isEmpty()) registration.register("admin@payshield.test", adminPw, Role.ADMIN);
            log.info("Demo users present");
        };
    }
}
```

**Step 4: Implement `ClockConfig` and `SecurityConfig`**

```java
// app/src/main/java/com/payshield/common/time/ClockConfig.java
package com.payshield.common.time;

import java.time.Clock;
import org.springframework.context.annotation.*;

@Configuration
public class ClockConfig {
    @Bean Clock clock() { return Clock.systemUTC(); }
}
```

```java
package com.payshield.config;

import org.springframework.context.annotation.*;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;

@Configuration
public class SecurityConfig {
    static final String WEBHOOKS = "/api/v1/webhooks/*";

    @Bean
    SecurityFilterChain web(HttpSecurity http) throws Exception {
        return http
            .authorizeHttpRequests(a -> a
                .requestMatchers("/css/**", "/js/**", "/fonts/**", "/img/**", "/webjars/**", "/login", "/error").permitAll()
                .requestMatchers(HttpMethod.POST, WEBHOOKS).permitAll()          // authenticated by HMAC, not session
                .requestMatchers("/actuator/health/**").permitAll()
                .requestMatchers("/admin/**", "/api/v1/admin/**", "/actuator/**").hasRole("ADMIN")
                .requestMatchers("/wallet/**", "/topups/**", "/api/v1/wallet/**", "/api/v1/topups/**", "/api/v1/client-health/**").hasRole("CUSTOMER")
                .anyRequest().authenticated())
            .formLogin(f -> f.loginPage("/login").defaultSuccessUrl("/", true).permitAll())
            .logout(l -> l.logoutSuccessUrl("/login?logout"))
            .csrf(c -> c.ignoringRequestMatchers(WEBHOOKS))                       // ONLY the webhook route
            .exceptionHandling(e -> e.defaultAuthenticationEntryPointFor(
                new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED), PathPatternRequestMatcher.withDefaults().matcher("/api/**")))
            .headers(h -> h
                .contentSecurityPolicy(csp -> csp.policyDirectives(
                    "default-src 'self'; script-src 'self'; style-src 'self'; img-src 'self' data:; font-src 'self'; "
                    + "connect-src 'self'; frame-ancestors 'none'; form-action 'self'; base-uri 'self'"))
                .frameOptions(f -> f.deny()))
            .build();
    }

    @Bean PasswordEncoder passwordEncoder() { return PasswordEncoderFactories.createDelegatingPasswordEncoder(); }
}
```

> CSP has no `'unsafe-inline'`. Templates therefore contain **no inline `<script>` and no `style=""` attributes**. Pass data through `data-*` attributes; dynamic sizes are set from JS through CSS custom properties (CSSOM is allowed).

**Step 5: Implement web controllers and the login page**

```java
package com.payshield.web;

import com.payshield.identity.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

@Controller
class HomeController {
    @GetMapping("/")
    String home(@AuthenticationPrincipal CustomerPrincipal user) {
        return user.role() == Role.ADMIN ? "redirect:/admin/reconciliation" : "redirect:/wallet";
    }
}

@Controller
class LoginController {
    @GetMapping("/login") String login() { return "login"; }
}
```

```java
package com.payshield.web;

import com.payshield.identity.CustomerPrincipal;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

/** Makes ${currentUser} available to every view without the Thymeleaf security extras module. */
@ControllerAdvice(annotations = org.springframework.stereotype.Controller.class)
class CurrentUserAdvice {
    @ModelAttribute("currentUser")
    CustomerPrincipal currentUser(@AuthenticationPrincipal CustomerPrincipal user) { return user; }
}
```

`templates/login.html`:

```html
<!DOCTYPE html>
<html lang="en" xmlns:th="http://www.thymeleaf.org"
      th:replace="~{fragments/layout :: page(title='Sign in', main=~{::main}, shell='customer')}">
<body>
<main id="main" class="ps-stack">
  <section class="ps-card" aria-labelledby="signin-title">
    <h1 id="signin-title" class="mb-1">Sign in</h1>
    <p class="text-secondary mb-4">Food app wallet · UPI simulation</p>
    <div th:if="${param.error}" class="ps-banner ps-banner--danger mb-3" role="alert">
      <i class="bi bi-exclamation-octagon" aria-hidden="true"></i><p>Email or password is incorrect.</p></div>
    <div th:if="${param.logout}" class="ps-banner ps-banner--pending mb-3" role="status">
      <i class="bi bi-info-circle" aria-hidden="true"></i><p>You have signed out.</p></div>
    <div th:if="${param.expired}" class="ps-banner ps-banner--pending mb-3" role="status">
      <i class="bi bi-clock-history" aria-hidden="true"></i><p>Your session ended. Please sign in again.</p></div>
    <form th:action="@{/login}" method="post" class="ps-stack">
      <div><label for="username" class="form-label">Email</label>
        <input id="username" name="username" type="email" class="form-control" autocomplete="username" required autofocus></div>
      <div><label for="password" class="form-label">Password</label>
        <input id="password" name="password" type="password" class="form-control" autocomplete="current-password" required></div>
      <button class="btn btn-primary w-100" type="submit">Sign in</button>
    </form>
  </section>
  <p class="text-center text-muted small mb-0">Demo environment. No real money, bank, PIN or OTP data is used.</p>
</main>
</body>
</html>
```

Add placeholder controllers so authorization rules can be asserted before the real pages exist:

```java
// app/src/main/java/com/payshield/web/PlaceholderControllers.java — DELETE in Task 1.12 / 3.9 when real controllers land.
package com.payshield.web;

import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

@Controller
class PlaceholderControllers {
    @GetMapping("/admin/reconciliation") String admin() { return "redirect:/"; }
}
```

**Step 6: Run** — `.\mvnw.cmd -pl app -am verify '-Dtest=NONE' '-Dsurefire.failIfNoSpecifiedTests=false' '-Dit.test=SecurityIT'` → PASS (7). (`/api/v1/wallet` returns 403 for admin even before the controller exists, because authorization runs first.)

**Step 7: Commit** — `git add app/src && git commit -m "feat(identity): form login, role-based access, CSP, demo seeding from env"`

### Task 1.5: Wallet read API and ledger entries

**Files:**
- Create: `app/src/main/java/com/payshield/wallet/{WalletEntry.java,EntryType.java,WalletEntryRepository.java,WalletQueryService.java,WalletApiController.java,WalletViews.java}`
- Create: `app/src/main/java/com/payshield/common/error/{ErrorCode.java,PayShieldException.java,ApiExceptionHandler.java}`
- Test: `app/src/test/java/com/payshield/wallet/WalletApiIT.java`

**Step 1: Write the failing IT**

```java
package com.payshield.wallet;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.payshield.support.*;
import java.util.UUID;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;

@IntegrationTest
class WalletApiIT {
    @Autowired MockMvc mvc; @Autowired JdbcClient jdbc;
    Fixtures fx;
    @BeforeEach void setUp() { fx = new Fixtures(jdbc); }

    @Test void returnsOwnBalanceAsPaiseDecimalAndFormatted() throws Exception {
        UUID c = fx.customer("CUSTOMER"); fx.wallet(c, 12_000_000);
        mvc.perform(get("/api/v1/wallet").with(user(TestUsers.customer(c))))
           .andExpect(status().isOk())
           .andExpect(jsonPath("$.balancePaise").value(12_000_000))
           .andExpect(jsonPath("$.balance").value(120000.00))
           .andExpect(jsonPath("$.balanceFormatted").value("₹1,20,000.00"));
    }

    @Test void entriesArePaginatedNewestFirstAndCapped() throws Exception {
        var g = fx.succeededUncredited(50_000);
        jdbc.sql("insert into wallet_entries(id,wallet_id,attempt_id,entry_type,amount_paise,balance_after_paise) values (?,?,?,'CREDIT',50000,50000)")
            .params(UUID.randomUUID(), g.walletId(), g.attemptId()).update();
        mvc.perform(get("/api/v1/wallet/entries?size=500").with(user(TestUsers.customer(g.customerId()))))
           .andExpect(status().isOk())
           .andExpect(jsonPath("$.items.length()").value(1))
           .andExpect(jsonPath("$.items[0].type").value("CREDIT"))
           .andExpect(jsonPath("$.items[0].amountFormatted").value("₹500.00"))
           .andExpect(jsonPath("$.size").value(100));
    }

    @Test void customerWithoutWalletGets404Problem() throws Exception {
        mvc.perform(get("/api/v1/wallet").with(user(TestUsers.customer())))
           .andExpect(status().isNotFound())
           .andExpect(jsonPath("$.code").value("NOT_FOUND"))
           .andExpect(jsonPath("$.type").value("urn:payshield:problem:NOT_FOUND"));
    }
}
```

**Step 2: Run** → FAIL (404 for all: no controller; NOT_FOUND body missing).

**Step 3: Implement the error model**

```java
package com.payshield.common.error;

import org.springframework.http.HttpStatus;

public enum ErrorCode {
    VALIDATION_FAILED(HttpStatus.BAD_REQUEST), IDEMPOTENCY_KEY_MISSING(HttpStatus.BAD_REQUEST),
    AMOUNT_OUT_OF_RANGE(HttpStatus.UNPROCESSABLE_ENTITY), NOT_FOUND(HttpStatus.NOT_FOUND),
    IDEMPOTENCY_KEY_REUSED(HttpStatus.CONFLICT), INTENT_NOT_PAYABLE(HttpStatus.CONFLICT),
    RISK_ASSESSMENT_REQUIRED(HttpStatus.CONFLICT), RISK_ASSESSMENT_EXPIRED(HttpStatus.CONFLICT),
    ACKNOWLEDGEMENT_REQUIRED(HttpStatus.CONFLICT), HARD_OUTAGE(HttpStatus.CONFLICT),
    RECHECK_TOO_SOON(HttpStatus.TOO_MANY_REQUESTS), STATUS_CHECK_TOO_SOON(HttpStatus.TOO_MANY_REQUESTS),
    INTERNAL(HttpStatus.INTERNAL_SERVER_ERROR);

    public final HttpStatus status;
    ErrorCode(HttpStatus status) { this.status = status; }
}
```

```java
package com.payshield.common.error;

import java.time.Duration;

public class PayShieldException extends RuntimeException {
    private final ErrorCode code; private final Duration retryAfter;
    public PayShieldException(ErrorCode code, String detail) { this(code, detail, null); }
    public PayShieldException(ErrorCode code, String detail, Duration retryAfter) { super(detail); this.code = code; this.retryAfter = retryAfter; }
    public ErrorCode code() { return code; }
    public Duration retryAfter() { return retryAfter; }
    public static PayShieldException notFound() { return new PayShieldException(ErrorCode.NOT_FOUND, "Resource not found."); }
}
```

```java
package com.payshield.common.error;

import java.net.URI;
import org.slf4j.*;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.*;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.*;

/** REST controllers only (HTML pages get PageExceptionAdvice, Task 1.12). Highest precedence wins for @RestController. */
@RestControllerAdvice(annotations = RestController.class)
@Order(Ordered.HIGHEST_PRECEDENCE)
public class ApiExceptionHandler {
    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    static ProblemDetail problem(ErrorCode code, String detail) {
        var pd = ProblemDetail.forStatusAndDetail(code.status, detail);
        pd.setType(URI.create("urn:payshield:problem:" + code.name()));
        pd.setTitle(code.name().replace('_', ' ').toLowerCase());
        pd.setProperty("code", code.name());
        return pd;
    }

    @ExceptionHandler(PayShieldException.class)
    ResponseEntity<ProblemDetail> handle(PayShieldException e) {
        var builder = ResponseEntity.status(e.code().status);
        if (e.retryAfter() != null) builder.header(HttpHeaders.RETRY_AFTER, Long.toString(Math.max(1, e.retryAfter().toSeconds())));
        return builder.body(problem(e.code(), e.getMessage()));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    ResponseEntity<ProblemDetail> handle(MethodArgumentNotValidException e) {
        return ResponseEntity.badRequest().body(problem(ErrorCode.VALIDATION_FAILED, "Request validation failed."));
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<ProblemDetail> handle(Exception e) {
        log.error("Unhandled exception type={}", e.getClass().getName(), e);
        return ResponseEntity.internalServerError().body(problem(ErrorCode.INTERNAL, "Something went wrong. Please try again."));
    }
}
```

> The catch-all must not swallow Spring Security's `AccessDeniedException` on API calls. Security exceptions are raised in the filter chain before MVC, so they never reach this advice. Keep the `SecurityIT` tests green to prove it.

**Step 4: Implement ledger entries, queries and the API**

```java
package com.payshield.wallet;
public enum EntryType { CREDIT, REVERSAL }
```

```java
package com.payshield.wallet;

import jakarta.persistence.*;
import java.time.Instant;
import java.util.UUID;

/** Immutable ledger row (DB trigger forbids UPDATE/DELETE). */
@Entity
@Table(name = "wallet_entries")
public class WalletEntry {
    @Id private UUID id;
    @Column(name = "wallet_id", nullable = false, updatable = false) private UUID walletId;
    @Column(name = "attempt_id", nullable = false, updatable = false) private UUID attemptId;
    @Enumerated(EnumType.STRING) @Column(name = "entry_type", nullable = false, updatable = false) private EntryType entryType;
    @Column(name = "amount_paise", nullable = false, updatable = false) private long amountPaise;
    @Column(name = "balance_after_paise", nullable = false, updatable = false) private long balanceAfterPaise;
    @Column(name = "created_at", nullable = false, updatable = false) private Instant createdAt;

    protected WalletEntry() {}
    private WalletEntry(UUID walletId, UUID attemptId, EntryType type, long amount, long balanceAfter, Instant at) {
        this.id = UUID.randomUUID(); this.walletId = walletId; this.attemptId = attemptId; this.entryType = type;
        this.amountPaise = amount; this.balanceAfterPaise = balanceAfter; this.createdAt = at;
    }
    public static WalletEntry credit(UUID walletId, UUID attemptId, long amount, long balanceAfter, Instant at) { return new WalletEntry(walletId, attemptId, EntryType.CREDIT, amount, balanceAfter, at); }
    public static WalletEntry reversal(UUID walletId, UUID attemptId, long amount, long balanceAfter, Instant at) { return new WalletEntry(walletId, attemptId, EntryType.REVERSAL, amount, balanceAfter, at); }

    public UUID getId() { return id; } public UUID getAttemptId() { return attemptId; } public EntryType getEntryType() { return entryType; }
    public long getAmountPaise() { return amountPaise; } public long getBalanceAfterPaise() { return balanceAfterPaise; } public Instant getCreatedAt() { return createdAt; }
}
```

```java
package com.payshield.wallet;

import java.util.*;
import org.springframework.data.domain.*;
import org.springframework.data.jpa.repository.JpaRepository;

public interface WalletEntryRepository extends JpaRepository<WalletEntry, UUID> {
    Page<WalletEntry> findByWalletIdOrderByCreatedAtDescIdDesc(UUID walletId, Pageable page);
    List<WalletEntry> findByAttemptIdOrderByCreatedAt(UUID attemptId);
}
```

```java
package com.payshield.wallet;

import com.payshield.common.money.Money;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;

public final class WalletViews {
    private WalletViews() {}
    public record Balance(UUID walletId, long balancePaise, BigDecimal balance, String balanceFormatted) {
        static Balance of(Wallet w) { return new Balance(w.getId(), w.getBalancePaise(), Money.toRupees(w.getBalancePaise()), Money.formatInr(w.getBalancePaise())); }
    }
    public record Entry(UUID id, UUID attemptId, EntryType type, long amountPaise, String amountFormatted, long balanceAfterPaise, Instant createdAt) {
        static Entry of(WalletEntry e) { return new Entry(e.getId(), e.getAttemptId(), e.getEntryType(), e.getAmountPaise(), Money.formatInr(e.getAmountPaise()), e.getBalanceAfterPaise(), e.getCreatedAt()); }
    }
    public record EntryPage(List<Entry> items, int page, int size, boolean hasNext) {}
}
```

```java
package com.payshield.wallet;

import com.payshield.common.error.PayShieldException;
import java.util.UUID;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(readOnly = true)
public class WalletQueryService {
    public static final int MAX_PAGE_SIZE = 100;
    private final WalletRepository wallets; private final WalletEntryRepository entries;
    WalletQueryService(WalletRepository wallets, WalletEntryRepository entries) { this.wallets = wallets; this.entries = entries; }

    public WalletViews.Balance balance(UUID customerId) {
        return wallets.findByCustomerId(customerId).map(WalletViews.Balance::of).orElseThrow(PayShieldException::notFound);
    }

    public WalletViews.EntryPage entries(UUID customerId, int page, int size) {
        var wallet = wallets.findByCustomerId(customerId).orElseThrow(PayShieldException::notFound);
        int capped = Math.clamp(size, 1, MAX_PAGE_SIZE);
        var result = entries.findByWalletIdOrderByCreatedAtDescIdDesc(wallet.getId(), PageRequest.of(Math.max(page, 0), capped));
        return new WalletViews.EntryPage(result.map(WalletViews.Entry::of).toList(), result.getNumber(), capped, result.hasNext());
    }
}
```

```java
package com.payshield.wallet;

import com.payshield.identity.CustomerPrincipal;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/wallet")
class WalletApiController {
    private final WalletQueryService query;
    WalletApiController(WalletQueryService query) { this.query = query; }

    @GetMapping WalletViews.Balance balance(@AuthenticationPrincipal CustomerPrincipal me) { return query.balance(me.id()); }

    @GetMapping("/entries")
    WalletViews.EntryPage entries(@AuthenticationPrincipal CustomerPrincipal me,
                                  @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size) {
        return query.entries(me.id(), page, size);
    }
}
```

**Step 5: Run** → PASS (3). **Step 6: Commit** — `git add app/src && git commit -m "feat(wallet): balance and paginated ledger API with ProblemDetail errors"`

### Task 1.6: Payment state model (pure, table-driven)

**Files:**
- Create: `app/src/main/java/com/payshield/payment/state/{ProviderStatus.java,WalletStatus.java,RecoveryStatus.java,TransitionResult.java,ProviderStatusTransitions.java,CustomerView.java}`
- Test: `app/src/test/java/com/payshield/payment/state/ProviderStatusTransitionsTest.java`, `CustomerViewTest.java`

**Step 1: Write the failing tests**

```java
package com.payshield.payment.state;

import static com.payshield.payment.state.ProviderStatus.*;
import static com.payshield.payment.state.TransitionResult.*;
import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class ProviderStatusTransitionsTest {
    @ParameterizedTest(name = "{0} -> {1} = {2}")
    @CsvSource({
        "NOT_STARTED, INITIATED, APPLIED", "NOT_STARTED, UNKNOWN, APPLIED", "INITIATED, PENDING, APPLIED",
        "UNKNOWN, PENDING, APPLIED", "PENDING, SUCCEEDED, APPLIED", "UNKNOWN, FAILED, APPLIED",
        "PENDING, UNKNOWN, REJECTED_REGRESSION", "SUCCEEDED, PENDING, REJECTED_REGRESSION",
        "SUCCEEDED, UNKNOWN, REJECTED_REGRESSION", "FAILED, PENDING, REJECTED_REGRESSION",
        "SUCCEEDED, FAILED, CONFLICT", "FAILED, SUCCEEDED, CONFLICT",
        "SUCCEEDED, SUCCEEDED, NO_OP", "PENDING, PENDING, NO_OP", "PENDING, NOT_STARTED, REJECTED_REGRESSION"
    })
    void evaluatesMonotonically(ProviderStatus from, ProviderStatus to, TransitionResult expected) {
        assertThat(ProviderStatusTransitions.evaluate(from, to)).isEqualTo(expected);
    }
}
```

```java
package com.payshield.payment.state;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Rows mirror spec §10's example table. Truthfulness: "paid"/"returned" only from verified facts. */
class CustomerViewTest {
    @ParameterizedTest(name = "{0}/{1}/{2} -> {3}")
    @CsvSource({
        "UNKNOWN,   NOT_CREDITED,     NONE,                   VERIFYING",
        "NOT_STARTED, NOT_CREDITED,   NONE,                   VERIFYING",
        "PENDING,   NOT_CREDITED,     NONE,                   PENDING",
        "SUCCEEDED, NOT_CREDITED,     RECONCILIATION_PENDING, PAID_CREDIT_PENDING",
        "SUCCEEDED, CREDIT_EXCEPTION, RECONCILIATION_PENDING, PAID_CREDIT_PENDING",
        "SUCCEEDED, CREDITED,         NONE,                   COMPLETED",
        "FAILED,    NOT_CREDITED,     NONE,                   FAILED",
        "SUCCEEDED, REVERSED,         REFUNDED,               REFUNDED",
        "SUCCEEDED, NOT_CREDITED,     REFUNDED,               REFUNDED",
        "SUCCEEDED, REVERSED,         REVERSED,               REVERSED",
        "SUCCEEDED, CREDITED,         REFUND_PENDING,         REFUND_PENDING",
        "UNKNOWN,   NOT_CREDITED,     ESCALATED,              UNDER_REVIEW",
        "SUCCEEDED, CREDITED,         ESCALATED,              COMPLETED"
    })
    void derivesFromVerifiedFacts(ProviderStatus p, WalletStatus w, RecoveryStatus r, CustomerView expected) {
        assertThat(CustomerView.derive(p, w, r)).isEqualTo(expected);
    }
}
```

**Step 2: Run** → FAIL (types missing).

**Step 3: Implement**

```java
package com.payshield.payment.state;

/** Rank defines monotonic order. SUCCEEDED and FAILED are terminal peers. */
public enum ProviderStatus {
    NOT_STARTED(0), INITIATED(1), UNKNOWN(2), PENDING(3), SUCCEEDED(4), FAILED(4);
    final int rank;
    ProviderStatus(int rank) { this.rank = rank; }
    public boolean isTerminal() { return this == SUCCEEDED || this == FAILED; }
    public boolean isUnresolved() { return !isTerminal(); }
}
```

```java
package com.payshield.payment.state;
public enum WalletStatus { NOT_CREDITED, CREDITED, CREDIT_EXCEPTION, REVERSED }
```

```java
package com.payshield.payment.state;
public enum RecoveryStatus { NONE, RECONCILIATION_PENDING, REFUND_PENDING, REFUNDED, REVERSED, ESCALATED }
```

```java
package com.payshield.payment.state;
public enum TransitionResult { APPLIED, NO_OP, REJECTED_REGRESSION, CONFLICT }
```

```java
package com.payshield.payment.state;

public final class ProviderStatusTransitions {
    private ProviderStatusTransitions() {}

    /** Duplicate/out-of-order evidence can never move a payment backwards; contradictory terminals escalate. */
    public static TransitionResult evaluate(ProviderStatus from, ProviderStatus to) {
        if (from == to) return TransitionResult.NO_OP;
        if (from.isTerminal()) return to.isTerminal() ? TransitionResult.CONFLICT : TransitionResult.REJECTED_REGRESSION;
        return to.rank > from.rank ? TransitionResult.APPLIED : TransitionResult.REJECTED_REGRESSION;
    }
}
```

```java
package com.payshield.payment.state;

/** Customer-facing status; copy is from spec §10 and is the ONLY wording the UI may use for these states. */
public enum CustomerView {
    AWAITING_PAYMENT("Ready to pay", "Ready to pay", "neutral", "bi-wallet2"),
    VERIFYING("Verifying", "Payment status is being verified. Do not retry this top-up yet.", "pending", "bi-hourglass-split"),
    PENDING("Pending", "Payment confirmation pending.", "pending", "bi-hourglass-split"),
    PAID_CREDIT_PENDING("Paid · crediting", "Payment confirmed; wallet credit is being resolved.", "pending", "bi-arrow-repeat"),
    COMPLETED("Completed", "Wallet credited successfully.", "success", "bi-check-circle"),
    FAILED("Failed", "Payment failed; check reversal status if money was deducted.", "danger", "bi-x-circle"),
    REVERSED("Reversed", "Reversal confirmed by the provider.", "neutral", "bi-arrow-counterclockwise"),
    REFUND_PENDING("Refund pending", "Refund requested; not yet confirmed by the provider.", "warning", "bi-hourglass"),
    REFUNDED("Refunded", "Refund confirmed by the provider.", "neutral", "bi-arrow-counterclockwise"),
    UNDER_REVIEW("Under review", "Our team is reviewing this payment. Do not pay again for this top-up.", "warning", "bi-life-preserver"),
    EXPIRED("Expired", "This top-up expired before payment. Start a new one.", "neutral", "bi-clock");

    public final String label, message, tone, icon;
    CustomerView(String label, String message, String tone, String icon) { this.label = label; this.message = message; this.tone = tone; this.icon = icon; }
    public String getLabel() { return label; } public String getMessage() { return message; }
    public String getTone() { return tone; } public String getIcon() { return icon; }

    public static CustomerView derive(ProviderStatus p, WalletStatus w, RecoveryStatus r) {
        switch (r) {
            case REFUNDED: return REFUNDED;
            case REVERSED: return REVERSED;
            case REFUND_PENDING: return REFUND_PENDING;
            case ESCALATED: if (!(p == ProviderStatus.SUCCEEDED && w == WalletStatus.CREDITED)) return UNDER_REVIEW;
            default: break;
        }
        return switch (p) {
            case NOT_STARTED, INITIATED, UNKNOWN -> VERIFYING;
            case PENDING -> PENDING;
            case SUCCEEDED -> w == WalletStatus.CREDITED ? COMPLETED : PAID_CREDIT_PENDING;
            case FAILED -> FAILED;
        };
    }
}
```

> Thymeleaf reads `view.tone`, `view.icon` and `view.label` through the getters above. This is the only place customer copy for payment states lives.

**Step 4: Run** → PASS (28). **Step 5: Commit** — `git add app/src && git commit -m "feat(payment): monotonic provider status transitions and truthful customer view"`

### Task 1.7: Audit log, attempt/intent entities, lock helper, exactly-once `WalletCreditService`

**Files:**
- Create: `app/src/main/java/com/payshield/common/audit/{Actor.java,AuditLog.java}`
- Create: `app/src/main/java/com/payshield/payment/{TopupIntent.java,IntentStatus.java,TopupIntentRepository.java,PaymentAttempt.java,InitiationOutcome.java,PaymentAttemptRepository.java,PaymentLocks.java}`
- Create: `app/src/main/java/com/payshield/wallet/{WalletCreditService.java,CreditFaultHook.java}`
- Test: `app/src/test/java/com/payshield/wallet/WalletCreditConcurrencyIT.java`

**Step 1: Write the failing IT**

```java
package com.payshield.wallet;

import static org.assertj.core.api.Assertions.assertThat;

import com.payshield.support.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

@IntegrationTest
class WalletCreditConcurrencyIT {
    @Autowired WalletCreditService credit; @Autowired JdbcClient jdbc;
    Fixtures fx;
    @BeforeEach void setUp() { fx = new Fixtures(jdbc); }

    @Test void concurrentCreditsPostExactlyOneEntry() throws Exception {
        var g = fx.succeededUncredited(50_000);
        int threads = 8;
        var start = new CountDownLatch(1);
        List<Future<WalletCreditService.Outcome>> results = new ArrayList<>();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < threads; i++) results.add(pool.submit(() -> { start.await(); return credit.creditVerifiedAttempt(g.attemptId()); }));
            start.countDown();
        }
        var outcomes = results.stream().map(f -> { try { return f.get(); } catch (Exception e) { throw new RuntimeException(e); } }).toList();

        assertThat(outcomes).containsOnlyOnce(WalletCreditService.Outcome.CREDITED);
        assertThat(outcomes).filteredOn(o -> o == WalletCreditService.Outcome.ALREADY_CREDITED).hasSize(threads - 1);
        assertThat(fx.entries(g.attemptId(), "CREDIT")).isEqualTo(1);
        assertThat(fx.balance(g.walletId())).isEqualTo(50_000);
        assertThat(jdbc.sql("select status from topup_intents where id = ?").param(g.intentId()).query(String.class).single()).isEqualTo("CLOSED");
        assertThat(jdbc.sql("select count(*) from audit_events where entity_id = ? and action = 'WALLET_CREDITED'").param(g.attemptId()).query(Integer.class).single()).isEqualTo(1);
    }

    @Test void refusesUnverifiedAttempt() {
        var c = fx.customer("CUSTOMER"); var w = fx.wallet(c, 0); var i = fx.intent(c, w, 50_000, "PAYING");
        var a = fx.attempt(i, w, 50_000, "PENDING", "NOT_CREDITED");
        assertThat(credit.creditVerifiedAttempt(a)).isEqualTo(WalletCreditService.Outcome.NOT_ELIGIBLE);
        assertThat(fx.balance(w)).isZero();
    }
}
```

**Step 2: Run** → FAIL (types missing).

**Step 3: Implement audit**

```java
package com.payshield.common.audit;

import java.util.UUID;

/** Audit actor ids. Never contains an email or other PII. */
public record Actor(String id) {
    public static final Actor SYSTEM = new Actor("system");
    public static Actor customer(UUID id) { return new Actor("customer:" + id); }
    public static Actor admin(UUID id) { return new Actor("admin:" + id); }
    public static Actor provider(String name) { return new Actor("provider:" + name); }
}
```

```java
package com.payshield.common.audit;

import java.sql.Timestamp;
import java.time.Clock;
import java.util.*;
import org.slf4j.MDC;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/** Append-only audit trail (DB trigger enforces). Joins the caller's transaction. */
@Component
public class AuditLog {
    public record Event(long id, String entityType, UUID entityId, String actor, String action, java.time.Instant occurredAt, String detailsJson) {}
    private final JdbcClient jdbc; private final JsonMapper json; private final Clock clock;
    public AuditLog(JdbcClient jdbc, JsonMapper json, Clock clock) { this.jdbc = jdbc; this.json = json; this.clock = clock; }

    public void record(String entityType, UUID entityId, Actor actor, String action, Map<String, ?> details) {
        jdbc.sql("""
            insert into audit_events(entity_type, entity_id, actor, action, occurred_at, correlation_id, details_json)
            values (:type, :id, :actor, :action, :at, :cid, cast(:details as jsonb))""")
            .param("type", entityType).param("id", entityId).param("actor", actor.id()).param("action", action)
            .param("at", Timestamp.from(clock.instant())).param("cid", MDC.get("correlationId"))
            .param("details", json.writeValueAsString(details == null ? Map.of() : details))
            .update();
    }

    public List<Event> timeline(String entityType, UUID entityId) {
        return jdbc.sql("select id, entity_type, entity_id, actor, action, occurred_at, details_json::text as details_json from audit_events where entity_type = ? and entity_id = ? order by id")
            .params(entityType, entityId)
            .query((rs, n) -> new Event(rs.getLong(1), rs.getString(2), rs.getObject(3, UUID.class), rs.getString(4), rs.getString(5),
                                        rs.getTimestamp(6).toInstant(), rs.getString(7)))
            .list();
    }
}
```

**Step 4: Implement intent and attempt entities, repositories and the lock helper**

```java
package com.payshield.payment;
public enum IntentStatus { OPEN, PAYING, CLOSED, EXPIRED }
```

```java
package com.payshield.payment;
public enum InitiationOutcome { ACCEPTED, REJECTED, INDETERMINATE }
```

```java
package com.payshield.payment;

import jakarta.persistence.*;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "topup_intents")
public class TopupIntent {
    @Id private UUID id;
    @Column(name = "customer_id", nullable = false, updatable = false) private UUID customerId;
    @Column(name = "wallet_id", nullable = false, updatable = false) private UUID walletId;
    @Column(name = "amount_paise", nullable = false, updatable = false) private long amountPaise;
    @Column(nullable = false, updatable = false) private String currency;
    @Column(name = "idempotency_key", nullable = false, updatable = false) private String idempotencyKey;
    @Column(name = "request_hash", nullable = false, updatable = false) private String requestHash;
    @Enumerated(EnumType.STRING) @Column(nullable = false) private IntentStatus status;
    @Column(name = "created_at", nullable = false, updatable = false) private Instant createdAt;
    @Column(name = "updated_at", nullable = false) private Instant updatedAt;
    @Column(name = "expires_at", nullable = false, updatable = false) private Instant expiresAt;
    @Version private long version;

    protected TopupIntent() {}
    public static TopupIntent open(UUID customerId, UUID walletId, long amountPaise, String idemKey, String requestHash, Instant now, Instant expiresAt) {
        var i = new TopupIntent();
        i.id = UUID.randomUUID(); i.customerId = customerId; i.walletId = walletId; i.amountPaise = amountPaise; i.currency = "INR";
        i.idempotencyKey = idemKey; i.requestHash = requestHash; i.status = IntentStatus.OPEN;
        i.createdAt = now; i.updatedAt = now; i.expiresAt = expiresAt;
        return i;
    }
    /** Payable = OPEN and not expired. An intent with a FAILED attempt returns to OPEN (retry eligible). */
    public boolean isPayable(Instant now) { return status == IntentStatus.OPEN && now.isBefore(expiresAt); }
    public void markPaying(Instant now) { status = IntentStatus.PAYING; updatedAt = now; }
    public void reopen(Instant now) { if (status == IntentStatus.PAYING) { status = IntentStatus.OPEN; updatedAt = now; } }
    public void close(Instant now) { status = IntentStatus.CLOSED; updatedAt = now; }
    public void expire(Instant now) { if (status == IntentStatus.OPEN) { status = IntentStatus.EXPIRED; updatedAt = now; } }

    public UUID getId() { return id; } public UUID getCustomerId() { return customerId; } public UUID getWalletId() { return walletId; }
    public long getAmountPaise() { return amountPaise; } public String getCurrency() { return currency; } public String getRequestHash() { return requestHash; }
    public IntentStatus getStatus() { return status; } public Instant getCreatedAt() { return createdAt; } public Instant getExpiresAt() { return expiresAt; }
}
```

```java
package com.payshield.payment;

import jakarta.persistence.LockModeType;
import java.util.*;
import org.springframework.data.jpa.repository.*;

public interface TopupIntentRepository extends JpaRepository<TopupIntent, UUID> {
    Optional<TopupIntent> findByCustomerIdAndIdempotencyKey(UUID customerId, String idempotencyKey);
    Optional<TopupIntent> findByIdAndCustomerId(UUID id, UUID customerId);
    List<TopupIntent> findTop10ByCustomerIdOrderByCreatedAtDesc(UUID customerId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select i from TopupIntent i where i.id = :id")
    Optional<TopupIntent> findByIdForUpdate(UUID id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select i from TopupIntent i where i.id = :id and i.customerId = :customerId")
    Optional<TopupIntent> findByIdAndCustomerIdForUpdate(UUID id, UUID customerId);
}
```

```java
package com.payshield.payment;

import com.payshield.payment.state.*;
import jakarta.persistence.*;
import java.time.Instant;
import java.util.*;

@Entity
@Table(name = "payment_attempts")
public class PaymentAttempt {
    @Id private UUID id;
    @Column(name = "intent_id", nullable = false, updatable = false) private UUID intentId;
    @Column(name = "wallet_id", nullable = false, updatable = false) private UUID walletId;
    @Column(name = "risk_assessment_id", updatable = false) private UUID riskAssessmentId;
    @Column(name = "amount_paise", nullable = false, updatable = false) private long amountPaise;
    @Column(nullable = false, updatable = false) private String currency;
    @Column(nullable = false, updatable = false) private String provider;
    @Column(name = "provider_reference") private String providerReference;
    @Column(name = "idempotency_key", nullable = false, updatable = false) private String idempotencyKey;
    @Enumerated(EnumType.STRING) @Column(name = "provider_status", nullable = false) private ProviderStatus providerStatus;
    @Enumerated(EnumType.STRING) @Column(name = "wallet_status", nullable = false) private WalletStatus walletStatus;
    @Enumerated(EnumType.STRING) @Column(name = "recovery_status", nullable = false) private RecoveryStatus recoveryStatus;
    @Enumerated(EnumType.STRING) @Column(name = "initiation_outcome") private InitiationOutcome initiationOutcome;
    @Column(name = "created_at", nullable = false, updatable = false) private Instant createdAt;
    @Column(name = "initiated_at") private Instant initiatedAt;
    @Column(name = "provider_verified_at") private Instant providerVerifiedAt;
    @Column(name = "updated_at", nullable = false) private Instant updatedAt;
    @Column(name = "next_check_at") private Instant nextCheckAt;
    @Version private long version;

    protected PaymentAttempt() {}

    public static PaymentAttempt start(TopupIntent intent, UUID riskAssessmentId, String provider, Instant now) {
        var a = new PaymentAttempt();
        a.id = UUID.randomUUID(); a.intentId = intent.getId(); a.walletId = intent.getWalletId(); a.riskAssessmentId = riskAssessmentId;
        a.amountPaise = intent.getAmountPaise(); a.currency = intent.getCurrency(); a.provider = provider;
        a.idempotencyKey = "ps-" + a.id;                       // stable across safe re-initiations
        a.providerStatus = ProviderStatus.NOT_STARTED; a.walletStatus = WalletStatus.NOT_CREDITED; a.recoveryStatus = RecoveryStatus.NONE;
        a.createdAt = now; a.updatedAt = now;
        return a;
    }

    public TransitionResult applyProviderStatus(ProviderStatus to, Instant now) {
        var r = ProviderStatusTransitions.evaluate(providerStatus, to);
        if (r == TransitionResult.APPLIED) {
            providerStatus = to; updatedAt = now;
            if (to.isTerminal()) { providerVerifiedAt = now; nextCheckAt = null; }
        }
        return r;
    }

    public void accepted(String providerReference, Instant now, Instant confirmationDeadline) {
        bindProviderReference(providerReference);
        initiationOutcome = InitiationOutcome.ACCEPTED;
        if (initiatedAt == null) initiatedAt = now;
        if (providerStatus.isUnresolved()) nextCheckAt = confirmationDeadline;
        updatedAt = now;
    }
    public void rejected(Instant now) {
        initiationOutcome = InitiationOutcome.REJECTED; if (initiatedAt == null) initiatedAt = now;
        applyProviderStatus(ProviderStatus.FAILED, now);
    }
    public void indeterminate(Instant now, Instant nextCheck) {
        initiationOutcome = InitiationOutcome.INDETERMINATE; if (initiatedAt == null) initiatedAt = now;
        applyProviderStatus(ProviderStatus.UNKNOWN, now);
        recoveryStatus = RecoveryStatus.RECONCILIATION_PENDING; nextCheckAt = nextCheck;
    }
    public void bindProviderReference(String ref) {
        if (providerReference == null) providerReference = ref;
        else if (!providerReference.equals(ref)) throw new IllegalStateException("provider reference changed");
    }

    public boolean isCreditEligible() {
        return providerStatus == ProviderStatus.SUCCEEDED
            && (walletStatus == WalletStatus.NOT_CREDITED || walletStatus == WalletStatus.CREDIT_EXCEPTION)
            && EnumSet.of(RecoveryStatus.NONE, RecoveryStatus.RECONCILIATION_PENDING, RecoveryStatus.ESCALATED).contains(recoveryStatus);
    }
    public void markWalletCredited(Instant now) {
        walletStatus = WalletStatus.CREDITED; updatedAt = now;
        if (recoveryStatus == RecoveryStatus.RECONCILIATION_PENDING) recoveryStatus = RecoveryStatus.NONE;
        nextCheckAt = null;
    }
    public void markCreditException(Instant now, Instant nextCheck) {
        walletStatus = WalletStatus.CREDIT_EXCEPTION; recoveryStatus = RecoveryStatus.RECONCILIATION_PENDING; nextCheckAt = nextCheck; updatedAt = now;
    }
    public void markWalletReversed(Instant now) { walletStatus = WalletStatus.REVERSED; updatedAt = now; }
    public void setRecovery(RecoveryStatus status, Instant now) { recoveryStatus = status; updatedAt = now; }
    public void escalate(Instant now) {
        if (EnumSet.of(RecoveryStatus.NONE, RecoveryStatus.RECONCILIATION_PENDING).contains(recoveryStatus)) recoveryStatus = RecoveryStatus.ESCALATED;
        updatedAt = now;
    }
    public void scheduleCheck(Instant at) { nextCheckAt = at; }
    public CustomerView view() { return CustomerView.derive(providerStatus, walletStatus, recoveryStatus); }

    public UUID getId() { return id; } public UUID getIntentId() { return intentId; } public UUID getWalletId() { return walletId; }
    public long getAmountPaise() { return amountPaise; } public String getCurrency() { return currency; } public String getProvider() { return provider; }
    public String getProviderReference() { return providerReference; } public String getIdempotencyKey() { return idempotencyKey; }
    public ProviderStatus getProviderStatus() { return providerStatus; } public WalletStatus getWalletStatus() { return walletStatus; }
    public RecoveryStatus getRecoveryStatus() { return recoveryStatus; } public Instant getCreatedAt() { return createdAt; }
    public Instant getInitiatedAt() { return initiatedAt; } public Instant getProviderVerifiedAt() { return providerVerifiedAt; }
    public Instant getNextCheckAt() { return nextCheckAt; }
}
```

```java
package com.payshield.payment;

import com.payshield.payment.state.ProviderStatus;
import jakarta.persistence.LockModeType;
import java.util.*;
import org.springframework.data.jpa.repository.*;

public interface PaymentAttemptRepository extends JpaRepository<PaymentAttempt, UUID> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select a from PaymentAttempt a where a.id = :id")
    Optional<PaymentAttempt> findByIdForUpdate(UUID id);

    @Query("select a.intentId from PaymentAttempt a where a.id = :id")
    Optional<UUID> findIntentIdById(UUID id);

    @Query("select a from PaymentAttempt a where a.intentId = :intentId and a.providerStatus <> com.payshield.payment.state.ProviderStatus.FAILED")
    Optional<PaymentAttempt> findLiveByIntentId(UUID intentId);

    Optional<PaymentAttempt> findFirstByIntentIdOrderByCreatedAtDesc(UUID intentId);
    List<PaymentAttempt> findByIntentIdOrderByCreatedAtDesc(UUID intentId);
}
```

```java
package com.payshield.payment;

import com.payshield.common.error.PayShieldException;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.*;

/** Enforces the global lock order: intent → attempt. Callers lock case/wallet afterwards. */
@Component
public class PaymentLocks {
    public record LockedAttempt(TopupIntent intent, PaymentAttempt attempt) {}
    private final TopupIntentRepository intents; private final PaymentAttemptRepository attempts;
    PaymentLocks(TopupIntentRepository intents, PaymentAttemptRepository attempts) { this.intents = intents; this.attempts = attempts; }

    @Transactional(propagation = Propagation.MANDATORY)
    public LockedAttempt lockAttempt(UUID attemptId) {
        UUID intentId = attempts.findIntentIdById(attemptId).orElseThrow(PayShieldException::notFound);   // intent_id is immutable
        var intent = intents.findByIdForUpdate(intentId).orElseThrow(PayShieldException::notFound);
        var attempt = attempts.findByIdForUpdate(attemptId).orElseThrow(PayShieldException::notFound);
        return new LockedAttempt(intent, attempt);
    }
}
```

**Step 5: Implement the credit service**

```java
package com.payshield.wallet;

import com.payshield.payment.PaymentAttempt;

/** Test-only fault injection seam (D4 magic amount ₹x.12). Production bean is a no-op. */
public interface CreditFaultHook {
    void beforeCredit(PaymentAttempt attempt);
    CreditFaultHook NONE = a -> {};
}
```

```java
package com.payshield.wallet;

import com.payshield.common.audit.*;
import com.payshield.payment.PaymentLocks;
import java.time.Clock;
import java.util.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class WalletCreditService {
    public enum Outcome { CREDITED, ALREADY_CREDITED, NOT_ELIGIBLE }
    private final PaymentLocks locks; private final WalletRepository wallets; private final WalletEntryRepository entries;
    private final AuditLog audit; private final Clock clock; private final CreditFaultHook faultHook;

    WalletCreditService(PaymentLocks locks, WalletRepository wallets, WalletEntryRepository entries, AuditLog audit, Clock clock,
                        ObjectProvider<CreditFaultHook> faultHook) {
        this.locks = locks; this.wallets = wallets; this.entries = entries; this.audit = audit; this.clock = clock;
        this.faultHook = faultHook.getIfAvailable(() -> CreditFaultHook.NONE);
    }

    /** Exactly-once: attempt row lock serialises callers; uq(attempt_id, entry_type) is the final backstop. */
    @Transactional
    public Outcome creditVerifiedAttempt(UUID attemptId) {
        var locked = locks.lockAttempt(attemptId);                 // intent → attempt
        var attempt = locked.attempt();
        if (attempt.getWalletStatus() == com.payshield.payment.state.WalletStatus.CREDITED) return Outcome.ALREADY_CREDITED;
        if (!attempt.isCreditEligible()) return Outcome.NOT_ELIGIBLE;
        faultHook.beforeCredit(attempt);
        var wallet = wallets.findByIdForUpdate(attempt.getWalletId()).orElseThrow();   // → wallet (last in lock order)
        var now = clock.instant();
        long balanceAfter = wallet.credit(attempt.getAmountPaise());
        entries.save(WalletEntry.credit(wallet.getId(), attemptId, attempt.getAmountPaise(), balanceAfter, now));
        attempt.markWalletCredited(now);
        locked.intent().close(now);
        audit.record("payment_attempt", attemptId, Actor.SYSTEM, "WALLET_CREDITED", Map.of("amountPaise", attempt.getAmountPaise()));
        return Outcome.CREDITED;
    }
}
```

**Step 6: Run** — `... '-Dit.test=WalletCreditConcurrencyIT'` → PASS (2). Rerun `SchemaConstraintsIT` → PASS (entities are validated against the schema at context start).

**Step 7: Commit** — `git add app/src && git commit -m "feat(wallet): exactly-once verified credit with lock ordering and audit trail"`

### Task 1.8: Create top-up intent (idempotent)

**Files:**
- Create: `app/src/main/java/com/payshield/payment/{TopupService.java,TopupApiController.java,TopupViews.java,PayShieldTopupProperties.java,IdempotencyKeys.java}`
- Test: `app/src/test/java/com/payshield/payment/TopupCreateIT.java`

**Step 1: Write the failing IT**

```java
package com.payshield.payment;

import static org.hamcrest.Matchers.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.payshield.support.*;
import java.util.UUID;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.*;

@IntegrationTest
class TopupCreateIT {
    @Autowired MockMvc mvc; @Autowired JdbcClient jdbc;
    UUID customer;

    @BeforeEach void setUp() { var fx = new Fixtures(jdbc); customer = fx.customer("CUSTOMER"); fx.wallet(customer, 0); }

    private ResultActions create(String key, String body) throws Exception {
        var req = post("/api/v1/topups").with(user(TestUsers.customer(customer))).with(csrf())
            .contentType(MediaType.APPLICATION_JSON).content(body);
        if (key != null) req.header("Idempotency-Key", key);
        return mvc.perform(req);
    }

    @Test void createsThenReplaysSameKey() throws Exception {
        String key = UUID.randomUUID().toString();
        String id = com.jayway.jsonpath.JsonPath.read(
            create(key, "{\"amountPaise\":50000,\"currency\":\"INR\"}").andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("OPEN")).andExpect(jsonPath("$.amountFormatted").value("₹500.00"))
                .andExpect(jsonPath("$.view").value("AWAITING_PAYMENT"))
                .andReturn().getResponse().getContentAsString(), "$.id");
        create(key, "{\"amountPaise\":50000,\"currency\":\"INR\"}").andExpect(status().isOk()).andExpect(jsonPath("$.id").value(id));
    }

    @Test void sameKeyDifferentBodyIs409() throws Exception {
        String key = UUID.randomUUID().toString();
        create(key, "{\"amountPaise\":50000,\"currency\":\"INR\"}").andExpect(status().isCreated());
        create(key, "{\"amountPaise\":60000,\"currency\":\"INR\"}").andExpect(status().isConflict())
            .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED"));
    }

    @Test void missingKeyIs400() throws Exception {
        create(null, "{\"amountPaise\":50000,\"currency\":\"INR\"}").andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_MISSING"));
    }

    @Test void amountOutsideRangeIs422() throws Exception {
        create(UUID.randomUUID().toString(), "{\"amountPaise\":99,\"currency\":\"INR\"}").andExpect(status().isUnprocessableEntity());
        create(UUID.randomUUID().toString(), "{\"amountPaise\":1000001,\"currency\":\"INR\"}").andExpect(jsonPath("$.code").value("AMOUNT_OUT_OF_RANGE"));
    }

    @Test void nonInrIs400() throws Exception {
        create(UUID.randomUUID().toString(), "{\"amountPaise\":50000,\"currency\":\"USD\"}").andExpect(status().isBadRequest());
    }
}
```

**Step 2: Run** → FAIL (404).

**Step 3: Implement**

```java
package com.payshield.payment;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("payshield.topup")
public record PayShieldTopupProperties(Duration intentTtl, long minPaise, long maxPaise) {
    public PayShieldTopupProperties {
        if (intentTtl == null) intentTtl = Duration.ofMinutes(15);
        if (minPaise <= 0) minPaise = 100;
        if (maxPaise <= 0) maxPaise = 1_000_000;
    }
}
```

```java
package com.payshield.payment;

import com.payshield.common.error.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.regex.Pattern;

public final class IdempotencyKeys {
    private static final Pattern VALID = Pattern.compile("[A-Za-z0-9-]{8,64}");
    private IdempotencyKeys() {}
    public static String require(String key) {
        if (key == null || !VALID.matcher(key).matches())
            throw new PayShieldException(ErrorCode.IDEMPOTENCY_KEY_MISSING, "Send an Idempotency-Key header (8-64 chars, letters, digits, hyphen).");
        return key;
    }
    public static String sha256(String canonical) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8))); }
        catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
}
```

```java
package com.payshield.payment;

import com.payshield.common.money.Money;
import com.payshield.payment.state.CustomerView;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public final class TopupViews {
    private TopupViews() {}

    public record AttemptView(UUID id, String providerReference, String providerStatus, String walletStatus, String recoveryStatus,
                              Instant createdAt, Instant providerVerifiedAt) {
        static AttemptView of(PaymentAttempt a) {
            return new AttemptView(a.getId(), a.getProviderReference(), a.getProviderStatus().name(), a.getWalletStatus().name(),
                                   a.getRecoveryStatus().name(), a.getCreatedAt(), a.getProviderVerifiedAt());
        }
    }

    /** `canPay` is the server's word on whether the Pay button may be shown; the UI never decides this itself. */
    public record TopupView(UUID id, long amountPaise, BigDecimal amount, String amountFormatted, String currency, String status,
                            Instant createdAt, Instant expiresAt, CustomerView view, String message, boolean canPay, AttemptView attempt) {}

    public static TopupView of(TopupIntent i, PaymentAttempt latest, Instant now) {
        CustomerView view = i.getStatus() == IntentStatus.EXPIRED ? CustomerView.EXPIRED
            : latest == null ? CustomerView.AWAITING_PAYMENT : latest.view();
        boolean canPay = i.isPayable(now) && (latest == null || latest.getProviderStatus() == com.payshield.payment.state.ProviderStatus.FAILED);
        return new TopupView(i.getId(), i.getAmountPaise(), Money.toRupees(i.getAmountPaise()), Money.formatInr(i.getAmountPaise()), i.getCurrency(),
                             i.getStatus().name(), i.getCreatedAt(), i.getExpiresAt(), view, view.message, canPay,
                             latest == null ? null : AttemptView.of(latest));
    }
}
```

```java
package com.payshield.payment;

import com.payshield.common.audit.*;
import com.payshield.common.error.*;
import com.payshield.wallet.WalletRepository;
import java.time.Clock;
import java.util.*;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class TopupService {
    public record CreateResult(TopupViews.TopupView view, boolean created) {}
    private final TopupIntentRepository intents; private final PaymentAttemptRepository attempts; private final WalletRepository wallets;
    private final PayShieldTopupProperties props; private final TransactionTemplate tx; private final AuditLog audit; private final Clock clock;

    TopupService(TopupIntentRepository intents, PaymentAttemptRepository attempts, WalletRepository wallets, PayShieldTopupProperties props,
                 TransactionTemplate tx, AuditLog audit, Clock clock) {
        this.intents = intents; this.attempts = attempts; this.wallets = wallets; this.props = props; this.tx = tx; this.audit = audit; this.clock = clock;
    }

    public CreateResult create(UUID customerId, String idempotencyKey, long amountPaise, String currency) {
        IdempotencyKeys.require(idempotencyKey);
        if (!"INR".equals(currency)) throw new PayShieldException(ErrorCode.VALIDATION_FAILED, "Only INR is supported.");
        if (amountPaise < props.minPaise() || amountPaise > props.maxPaise())
            throw new PayShieldException(ErrorCode.AMOUNT_OUT_OF_RANGE, "Amount must be between %s and %s."
                .formatted(com.payshield.common.money.Money.formatInr(props.minPaise()), com.payshield.common.money.Money.formatInr(props.maxPaise())));
        String hash = IdempotencyKeys.sha256("v1|" + amountPaise + "|" + currency);
        return intents.findByCustomerIdAndIdempotencyKey(customerId, idempotencyKey)
            .map(existing -> replay(existing, hash))
            .orElseGet(() -> insertOrReplay(customerId, idempotencyKey, amountPaise, hash));
    }

    private CreateResult insertOrReplay(UUID customerId, String key, long amountPaise, String hash) {
        try {
            return tx.execute(s -> {
                var wallet = wallets.findByCustomerId(customerId).orElseThrow(PayShieldException::notFound);
                var now = clock.instant();
                var intent = intents.saveAndFlush(TopupIntent.open(customerId, wallet.getId(), amountPaise, key, hash, now, now.plus(props.intentTtl())));
                audit.record("topup_intent", intent.getId(), Actor.customer(customerId), "INTENT_CREATED", Map.of("amountPaise", amountPaise));
                return new CreateResult(TopupViews.of(intent, null, now), true);
            });
        } catch (DataIntegrityViolationException race) {          // concurrent request with the same key won
            return intents.findByCustomerIdAndIdempotencyKey(customerId, key).map(e -> replay(e, hash)).orElseThrow(() -> race);
        }
    }

    private CreateResult replay(TopupIntent existing, String hash) {
        if (!existing.getRequestHash().equals(hash))
            throw new PayShieldException(ErrorCode.IDEMPOTENCY_KEY_REUSED, "This Idempotency-Key was already used with a different request.");
        var latest = attempts.findFirstByIntentIdOrderByCreatedAtDesc(existing.getId()).orElse(null);
        return new CreateResult(TopupViews.of(existing, latest, clock.instant()), false);
    }

    public TopupViews.TopupView get(UUID customerId, UUID intentId) {
        var intent = intents.findByIdAndCustomerId(intentId, customerId).orElseThrow(PayShieldException::notFound);
        var latest = attempts.findFirstByIntentIdOrderByCreatedAtDesc(intentId).orElse(null);
        return TopupViews.of(intent, latest, clock.instant());
    }
}
```

```java
package com.payshield.payment;

import com.payshield.identity.CustomerPrincipal;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.util.UUID;
import org.springframework.http.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/topups")
class TopupApiController {
    record CreateTopupRequest(@NotNull Long amountPaise, @NotBlank String currency) {}
    private final TopupService topups;
    TopupApiController(TopupService topups) { this.topups = topups; }

    @PostMapping
    ResponseEntity<TopupViews.TopupView> create(@AuthenticationPrincipal CustomerPrincipal me,
                                                @RequestHeader(name = "Idempotency-Key", required = false) String key,
                                                @Valid @RequestBody CreateTopupRequest body) {
        var result = topups.create(me.id(), key, body.amountPaise(), body.currency());
        return ResponseEntity.status(result.created() ? HttpStatus.CREATED : HttpStatus.OK).body(result.view());
    }

    @GetMapping("/{id}")
    TopupViews.TopupView get(@AuthenticationPrincipal CustomerPrincipal me, @PathVariable UUID id) { return topups.get(me.id(), id); }
}
```

**Step 4: Run** → PASS (5). Also add `nonOwnerGets404` to the IT (another customer GETs `/api/v1/topups/{id}` → 404 `NOT_FOUND`) and rerun → PASS.

**Step 5: Commit** — `git add app/src && git commit -m "feat(payment): idempotent top-up intent creation with 409 on key reuse"`

### Task 1.9: Simulator — HEALTHY flow, bearer auth, signed webhooks

**Files:**
- Create: `simulator/src/main/resources/application.yml`, `simulator/src/test/resources/application-test.yml`
- Create: `simulator/src/main/java/com/payshield/simulator/config/SimProperties.java`
- Create: `simulator/src/main/java/com/payshield/simulator/auth/ApiKeyFilter.java`
- Create: `simulator/src/main/java/com/payshield/simulator/ledger/{SimPayment.java,SimPaymentStore.java}`
- Create: `simulator/src/main/java/com/payshield/simulator/scenario/{Scenario.java,ScenarioEngine.java}`
- Create: `simulator/src/main/java/com/payshield/simulator/webhook/{WebhookSigner.java,WebhookDispatcher.java,WebhookEvent.java}`
- Create: `simulator/src/main/java/com/payshield/simulator/api/{PaymentsController.java,HealthController.java}`
- Test: `simulator/src/test/java/com/payshield/simulator/webhook/WebhookSignerTest.java`, `simulator/src/test/java/com/payshield/simulator/HealthyFlowTest.java`

**Step 1: Write the failing tests**

```java
package com.payshield.simulator.webhook;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/** Shared vector: the app's verifier test (Task 3.1) asserts the SAME value. Computed 2026-11-27. */
class WebhookSignerTest {
    @Test void matchesKnownVector() {
        byte[] body = "{\"eventId\":\"evt_test_1\",\"type\":\"payment.succeeded\"}".getBytes(StandardCharsets.UTF_8);
        assertThat(WebhookSigner.header("whsec_test_vector_0001", 1764230400L, body))
            .isEqualTo("t=1764230400,v1=ca9169e8d4c26c2b4de9066a39f38cf790f4a02b2de600f3e2fa739645bb6615");
    }
}
```

```java
package com.payshield.simulator;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.payshield.simulator.webhook.WebhookSigner;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.*;
import org.springframework.test.context.*;
import org.springframework.web.client.RestClient;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class HealthyFlowTest {
    static final String KEY = "test-sim-api-key-000000000000000000";
    @RegisterExtension static WireMockExtension app = WireMockExtension.newInstance().options(wireMockConfig().dynamicPort()).build();
    @DynamicPropertySource static void props(DynamicPropertyRegistry r) {
        r.add("sim.webhook-url", () -> app.baseUrl() + "/api/v1/webhooks/simupi");
    }
    @LocalServerPort int port;

    RestClient client(String key) {
        return RestClient.builder().baseUrl("http://localhost:" + port).defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + key)
            .defaultStatusHandler(s -> true, (req, res) -> {}).build();
    }
    ResponseEntity<Map> create(String key, String idem, long amount) {
        return client(key).post().uri("/sim/v1/payments").header("Idempotency-Key", idem).contentType(MediaType.APPLICATION_JSON)
            .body(Map.of("merchantReference", idem.replace("ps-", ""), "amountPaise", amount, "currency", "INR")).retrieve().toEntity(Map.class);
    }

    @Test void healthyPaymentIsAcceptedThenSucceedsWithSignedWebhook() {
        app.stubFor(post("/api/v1/webhooks/simupi").willReturn(ok()));
        var res = create(KEY, "ps-11111111-aaaa", 50_000);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(res.getBody()).containsEntry("status", "PENDING");

        await().atMost(Duration.ofSeconds(3)).untilAsserted(() -> app.verify(1, postRequestedFor(urlEqualTo("/api/v1/webhooks/simupi"))));
        var delivered = app.getAllServeEvents().getFirst().getRequest();
        String header = delivered.getHeader("PayShield-Signature");
        long t = Long.parseLong(header.substring(2, header.indexOf(',')));
        assertThat(header).isEqualTo(WebhookSigner.header("whsec_test_primary_00000000000000000", t, delivered.getBody()));
        assertThat(delivered.getBodyAsString()).contains("\"type\":\"payment.succeeded\"").contains("\"amountPaise\":50000");

        var lookup = client(KEY).get().uri("/sim/v1/payments/{ref}", "11111111-aaaa").retrieve().toEntity(Map.class);
        assertThat(lookup.getBody()).containsEntry("status", "SUCCEEDED");
    }

    @Test void sameIdempotencyKeyReplaysAndDifferentBodyConflicts() {
        var first = create(KEY, "ps-22222222-bbbb", 50_000);
        var again = create(KEY, "ps-22222222-bbbb", 50_000);
        assertThat(again.getBody().get("providerReference")).isEqualTo(first.getBody().get("providerReference"));
        assertThat(create(KEY, "ps-22222222-bbbb", 60_000).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }

    @Test void rejectsMissingOrWrongApiKey() {
        assertThat(create("wrong-key-000000000000000000000000000", "ps-33333333-cccc", 50_000).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test void unknownReferenceIs404() {
        assertThat(client(KEY).get().uri("/sim/v1/payments/nope").retrieve().toEntity(Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }
}
```

`simulator/src/test/resources/application-test.yml`:

```yaml
sim:
  api-key: test-sim-api-key-000000000000000000
  admin-token: test-sim-admin-token-0000000000000000
  webhook-secret: whsec_test_primary_00000000000000000
  delay-scale: 0.05
```

**Step 2: Run** — `.\mvnw.cmd -pl simulator -am test '-Dtest=WebhookSignerTest,HealthyFlowTest' '-Dsurefire.failIfNoSpecifiedTests=false'` → FAIL (types missing).

**Step 3: Implement config and auth**

`simulator/src/main/resources/application.yml`:

```yaml
server.port: 8090
spring:
  application.name: payshield-simulator
  threads.virtual.enabled: true
management.endpoints.web.exposure.include: health
logging.pattern.level: "%5p [cid=%X{correlationId:-}]"
sim:
  api-key: ${SIM_API_KEY:}
  admin-token: ${SIM_ADMIN_TOKEN:}
  webhook-url: ${SIM_WEBHOOK_URL:http://localhost:8080/api/v1/webhooks/simupi}
  webhook-secret: ${PAYSHIELD_WEBHOOK_SECRET:}
  seed: ${SIM_SEED:42}
  delay-scale: 1.0
  callback-delay-min: 1s
  callback-delay-max: 3s
```

```java
package com.payshield.simulator.config;

import java.net.URI;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("sim")
public record SimProperties(String apiKey, String adminToken, URI webhookUrl, String webhookSecret, long seed,
                            double delayScale, Duration callbackDelayMin, Duration callbackDelayMax) {
    public SimProperties {
        requireSecret("SIM_API_KEY", apiKey);
        requireSecret("PAYSHIELD_WEBHOOK_SECRET", webhookSecret);
        if (delayScale <= 0) delayScale = 1.0;
        if (callbackDelayMin == null) callbackDelayMin = Duration.ofSeconds(1);
        if (callbackDelayMax == null) callbackDelayMax = Duration.ofSeconds(3);
    }
    private static void requireSecret(String name, String value) {
        if (value == null || value.length() < 32) throw new IllegalStateException(name + " must be set and at least 32 characters");
    }
    /** Scales simulated delays (tests use 0.05). */
    public Duration scaled(Duration d) { return Duration.ofMillis(Math.max(1, Math.round(d.toMillis() * delayScale))); }
}
```

```java
package com.payshield.simulator.auth;

import com.payshield.simulator.config.SimProperties;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
class ApiKeyFilter extends OncePerRequestFilter {
    private final byte[] expected;
    ApiKeyFilter(SimProperties props) { this.expected = ("Bearer " + props.apiKey()).getBytes(StandardCharsets.UTF_8); }

    @Override protected boolean shouldNotFilter(HttpServletRequest req) { return !req.getRequestURI().startsWith("/sim/v1/"); }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain) throws ServletException, IOException {
        String header = req.getHeader("Authorization");
        if (header == null || !MessageDigest.isEqual(expected, header.getBytes(StandardCharsets.UTF_8))) {
            res.setStatus(401); res.setContentType("application/json"); res.getWriter().write("{\"error\":\"unauthorized\"}");
            return;
        }
        chain.doFilter(req, res);
    }
}
```

**Step 4: Implement the ledger, the webhook signer and the dispatcher**

```java
package com.payshield.simulator.ledger;

import com.payshield.simulator.scenario.Scenario;
import java.time.Instant;

public record SimPayment(String providerReference, String merchantReference, String idempotencyKey, String requestHash,
                         long amountPaise, String currency, Scenario scenario, Status status, Recovery recovery, Instant createdAt) {
    public enum Status { PENDING, SUCCEEDED, FAILED }
    public enum Recovery { NONE, REVERSED, REFUND_PENDING, REFUNDED }
    public SimPayment withStatus(Status s) { return new SimPayment(providerReference, merchantReference, idempotencyKey, requestHash, amountPaise, currency, scenario, s, recovery, createdAt); }
    public SimPayment withRecovery(Recovery r) { return new SimPayment(providerReference, merchantReference, idempotencyKey, requestHash, amountPaise, currency, scenario, status, r, createdAt); }
}
```

```java
package com.payshield.simulator.ledger;

import com.payshield.simulator.scenario.Scenario;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.UnaryOperator;
import org.springframework.stereotype.Component;

/** In-memory provider ledger (the simulator is a test double; durability is the merchant's responsibility). */
@Component
public class SimPaymentStore {
    public sealed interface CreateResult { record Created(SimPayment p) implements CreateResult {} record Replayed(SimPayment p) implements CreateResult {} record Conflict() implements CreateResult {} }
    private static final char[] ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789".toCharArray();
    private final Map<String, SimPayment> byMerchantRef = new ConcurrentHashMap<>();
    private final Map<String, String> refByKey = new ConcurrentHashMap<>();
    private final SecureRandom random = new SecureRandom();

    public synchronized CreateResult create(String key, String merchantRef, long amountPaise, String currency, String requestHash, Scenario scenario) {
        var existingRef = refByKey.get(key);
        if (existingRef != null) {
            var existing = byMerchantRef.get(existingRef);
            return existing.requestHash().equals(requestHash) ? new CreateResult.Replayed(existing) : new CreateResult.Conflict();
        }
        var p = new SimPayment(newReference(), merchantRef, key, requestHash, amountPaise, currency, scenario, SimPayment.Status.PENDING, SimPayment.Recovery.NONE, Instant.now());
        byMerchantRef.put(merchantRef, p); refByKey.put(key, merchantRef);
        return new CreateResult.Created(p);
    }
    public Optional<SimPayment> find(String merchantRef) { return Optional.ofNullable(byMerchantRef.get(merchantRef)); }
    public SimPayment update(String merchantRef, UnaryOperator<SimPayment> change) { return byMerchantRef.computeIfPresent(merchantRef, (k, v) -> change.apply(v)); }

    private String newReference() {
        var sb = new StringBuilder("SIM-");
        for (int i = 0; i < 10; i++) sb.append(ALPHABET[random.nextInt(ALPHABET.length)]);
        return sb.toString();
    }
}
```

```java
package com.payshield.simulator.webhook;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** v1 = HMAC_SHA256(secret, t + "." + rawBody) — the timestamp is bound to the exact body bytes. */
public final class WebhookSigner {
    private WebhookSigner() {}
    public static String header(String secret, long epochSeconds, byte[] body) {
        try {
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            mac.update((epochSeconds + ".").getBytes(StandardCharsets.US_ASCII));
            return "t=" + epochSeconds + ",v1=" + HexFormat.of().formatHex(mac.doFinal(body));
        } catch (GeneralSecurityException e) { throw new IllegalStateException(e); }
    }
}
```

```java
package com.payshield.simulator.webhook;

import java.time.Instant;

public record WebhookEvent(String eventId, String type, Instant occurredAt, Data data) {
    public record Data(String providerReference, String merchantReference, long amountPaise, String currency, String status, String recovery) {}
}
```

```java
package com.payshield.simulator.webhook;

import com.payshield.simulator.config.SimProperties;
import java.time.*;
import org.slf4j.*;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.json.JsonMapper;

@Component
public class WebhookDispatcher {
    private static final Logger log = LoggerFactory.getLogger(WebhookDispatcher.class);
    private final RestClient client; private final JsonMapper json; private final SimProperties props;

    WebhookDispatcher(RestClient.Builder builder, JsonMapper json, SimProperties props) {
        this.client = builder.build(); this.json = json; this.props = props;
    }

    /** Sends once, retrying up to 3x on 5xx/IO like a real provider. `secret` lets BAD_SIGNATURE sign with a wrong key. */
    public void send(WebhookEvent event, String secret) {
        byte[] body = json.writeValueAsBytes(event);
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                var status = client.post().uri(props.webhookUrl()).contentType(MediaType.APPLICATION_JSON)
                    .header("PayShield-Signature", WebhookSigner.header(secret, Instant.now().getEpochSecond(), body))
                    .body(body).retrieve().onStatus(s -> true, (req, res) -> {}).toBodilessEntity().getStatusCode();
                log.info("webhook delivered event={} type={} status={}", event.eventId(), event.type(), status.value());
                if (!status.is5xxServerError()) return;
            } catch (RuntimeException e) {
                log.warn("webhook delivery failed event={} attempt={} error={}", event.eventId(), attempt, e.getClass().getSimpleName());
            }
            sleep(props.scaled(Duration.ofSeconds(2L * attempt)));
        }
    }
    private static void sleep(Duration d) { try { Thread.sleep(d); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } }
}
```

**Step 5: Implement scenario engine (HEALTHY only for now) and controllers**

```java
package com.payshield.simulator.scenario;

/** D4 magic amounts: the paise part selects the scenario. Extended in Task 2.1. */
public enum Scenario {
    HEALTHY;
    public static Scenario fromAmount(long amountPaise) { return HEALTHY; }
}
```

```java
package com.payshield.simulator.scenario;

import com.payshield.simulator.config.SimProperties;
import com.payshield.simulator.ledger.*;
import com.payshield.simulator.webhook.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.stereotype.Component;

@Component
public class ScenarioEngine {
    private final SimPaymentStore store; private final WebhookDispatcher webhooks; private final SimProperties props;
    private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(2, Thread.ofVirtual().factory());
    private final SplittableRandom random;

    ScenarioEngine(SimPaymentStore store, WebhookDispatcher webhooks, SimProperties props) {
        this.store = store; this.webhooks = webhooks; this.props = props; this.random = new SplittableRandom(props.seed());
    }

    /** Called after a NEW payment is stored. */
    public void onCreated(SimPayment p) {
        after(callbackDelay(), () -> settle(p.merchantReference(), SimPayment.Status.SUCCEEDED, true));
    }

    void settle(String merchantRef, SimPayment.Status status, boolean notify) {
        var updated = store.update(merchantRef, p -> p.withStatus(status));
        if (notify && updated != null) webhooks.send(event(updated, "payment." + status.name().toLowerCase()), props.webhookSecret());
    }

    WebhookEvent event(SimPayment p, String type) {
        return new WebhookEvent("evt_" + UUID.randomUUID().toString().replace("-", ""), type, Instant.now(),
            new WebhookEvent.Data(p.providerReference(), p.merchantReference(), p.amountPaise(), p.currency(), p.status().name(), p.recovery().name()));
    }

    Duration callbackDelay() {
        long min = props.callbackDelayMin().toMillis(), max = props.callbackDelayMax().toMillis();
        return props.scaled(Duration.ofMillis(min + (synchronizedNext(max - min + 1))));
    }
    private synchronized long synchronizedNext(long bound) { return random.nextLong(bound); }
    void after(Duration delay, Runnable task) { scheduler.schedule(task, delay.toMillis(), TimeUnit.MILLISECONDS); }
}
```

```java
package com.payshield.simulator.api;

import com.payshield.simulator.ledger.*;
import com.payshield.simulator.scenario.*;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/sim/v1/payments")
class PaymentsController {
    record CreatePaymentRequest(@NotBlank @Size(max = 64) String merchantReference, @Positive long amountPaise, @Pattern(regexp = "INR") String currency) {}
    record PaymentResponse(String providerReference, String merchantReference, long amountPaise, String currency, String status, String recovery) {
        static PaymentResponse of(SimPayment p) { return new PaymentResponse(p.providerReference(), p.merchantReference(), p.amountPaise(), p.currency(), p.status().name(), p.recovery().name()); }
    }
    private final SimPaymentStore store; private final ScenarioEngine engine;
    PaymentsController(SimPaymentStore store, ScenarioEngine engine) { this.store = store; this.engine = engine; }

    @PostMapping
    ResponseEntity<PaymentResponse> create(@RequestHeader("Idempotency-Key") String key, @Valid @RequestBody CreatePaymentRequest req) {
        String hash = sha256(req.merchantReference() + "|" + req.amountPaise() + "|" + req.currency());
        return switch (store.create(key, req.merchantReference(), req.amountPaise(), req.currency(), hash, Scenario.fromAmount(req.amountPaise()))) {
            case SimPaymentStore.CreateResult.Created c -> { engine.onCreated(c.p()); yield ResponseEntity.status(HttpStatus.CREATED).body(PaymentResponse.of(c.p())); }
            case SimPaymentStore.CreateResult.Replayed r -> ResponseEntity.ok(PaymentResponse.of(r.p()));
            case SimPaymentStore.CreateResult.Conflict x -> ResponseEntity.status(HttpStatus.CONFLICT).build();
        };
    }

    @GetMapping("/{merchantReference}")
    ResponseEntity<PaymentResponse> lookup(@PathVariable String merchantReference) {
        return store.find(merchantReference).map(PaymentResponse::of).map(ResponseEntity::ok).orElse(ResponseEntity.notFound().build());
    }

    private static String sha256(String s) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8))); }
        catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
}
```

```java
package com.payshield.simulator.api;

import java.util.Map;
import org.springframework.web.bind.annotation.*;

/** Provider status feed and simulated merchant dependency. Degraded by chaos episodes in Task 2.2. */
@RestController
@RequestMapping("/sim/v1")
class HealthController {
    @GetMapping("/health") Map<String, String> providerHealth() { return Map.of("status", "UP"); }
    @GetMapping("/merchant/ping") Map<String, String> merchantPing() { return Map.of("status", "UP"); }
}
```

**Step 6: Run** → PASS (5). **Step 7: Commit** — `git add simulator && git commit -m "feat(simulator): healthy UPI flow, bearer auth, idempotent create, HMAC-signed webhooks"`

### Task 1.10: Provider adapter in `app` (bounded timeouts, honest outcomes)

**Files:**
- Create: `app/src/main/java/com/payshield/payment/provider/{PaymentProvider.java,ProviderPaymentRequest.java,InitiationResult.java,LookupResult.java,ProviderPaymentSnapshot.java,RecoveryEvidence.java,SimUpiProperties.java,SimUpiPaymentProvider.java}`
- Create: `app/src/test/java/com/payshield/support/IntegrationTestBase.java` (shared WireMock provider stub)
- Modify: `app/src/test/java/com/payshield/PostgresSmokeIT.java` and all earlier ITs → `extends IntegrationTestBase` (keep `@IntegrationTest` on the base only)
- Test: `app/src/test/java/com/payshield/payment/provider/SimUpiPaymentProviderIT.java`

**Step 1: Write `IntegrationTestBase`**

```java
package com.payshield.support;

import com.github.tomakehurst.wiremock.WireMockServer;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.test.context.*;

import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;

/**
 * All ITs extend this. One WireMock "provider" per JVM + one inherited @DynamicPropertySource
 * means every IT shares ONE cached Spring context (and one PostgreSQL container).
 */
@IntegrationTest
public abstract class IntegrationTestBase {
    protected static final WireMockServer PROVIDER = new WireMockServer(wireMockConfig().dynamicPort());
    static { PROVIDER.start(); }

    @DynamicPropertySource
    static void providerProps(DynamicPropertyRegistry r) {
        r.add("payshield.provider.simupi.base-url", PROVIDER::baseUrl);
    }

    @BeforeEach
    void resetProvider() { PROVIDER.resetAll(); }
}
```

Move `@IntegrationTest` off the earlier IT classes and make each `extends IntegrationTestBase`. Rerun them all:
`.\mvnw.cmd -pl app -am verify '-Dtest=NONE' '-Dsurefire.failIfNoSpecifiedTests=false'` → all PASS, and the log shows **one** PostgreSQL container start.

**Step 2: Write the failing adapter IT**

```java
package com.payshield.payment.provider;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.assertj.core.api.Assertions.assertThat;

import com.payshield.payment.state.ProviderStatus;
import com.payshield.support.IntegrationTestBase;
import java.time.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class SimUpiPaymentProviderIT extends IntegrationTestBase {
    @Autowired SimUpiPaymentProvider provider;
    static final ProviderPaymentRequest REQ = new ProviderPaymentRequest("11111111-2222-3333-4444-555555555555", 50_000, "INR");

    @Test void acceptedOn201WithBearerAndIdempotencyKey() {
        PROVIDER.stubFor(post("/sim/v1/payments").willReturn(aResponse().withStatus(201).withHeader("Content-Type", "application/json")
            .withBody("{\"providerReference\":\"SIM-ABC\",\"merchantReference\":\"" + REQ.merchantReference() + "\",\"amountPaise\":50000,\"currency\":\"INR\",\"status\":\"PENDING\",\"recovery\":\"NONE\"}")));
        var r = provider.initiate(REQ, "ps-key-1");
        assertThat(r).isEqualTo(new InitiationResult.Accepted("SIM-ABC", ProviderStatus.PENDING));
        PROVIDER.verify(postRequestedFor(urlEqualTo("/sim/v1/payments"))
            .withHeader("Authorization", equalTo("Bearer test-sim-api-key-000000000000000000"))
            .withHeader("Idempotency-Key", equalTo("ps-key-1")));
    }

    @Test void rejectedOn400() {
        PROVIDER.stubFor(post("/sim/v1/payments").willReturn(aResponse().withStatus(400)));
        assertThat(provider.initiate(REQ, "k")).isInstanceOf(InitiationResult.Rejected.class);
    }

    @Test void indeterminateOn5xxAnd409() {
        PROVIDER.stubFor(post("/sim/v1/payments").willReturn(aResponse().withStatus(503)));
        assertThat(provider.initiate(REQ, "k")).isInstanceOf(InitiationResult.Indeterminate.class);
        PROVIDER.stubFor(post("/sim/v1/payments").willReturn(aResponse().withStatus(409)));
        assertThat(provider.initiate(REQ, "k")).isInstanceOf(InitiationResult.Indeterminate.class);
    }

    @Test void timeoutIsIndeterminateAndBounded() {
        PROVIDER.stubFor(post("/sim/v1/payments").willReturn(aResponse().withStatus(201).withFixedDelay(5_000)));
        var start = Instant.now();
        assertThat(provider.initiate(REQ, "k")).isInstanceOf(InitiationResult.Indeterminate.class);
        assertThat(Duration.between(start, Instant.now())).isLessThan(Duration.ofMillis(4_000));
    }

    @Test void lookupMapsFoundNotFoundAndUnavailable() {
        PROVIDER.stubFor(get("/sim/v1/payments/" + REQ.merchantReference()).willReturn(okJson(
            "{\"providerReference\":\"SIM-ABC\",\"merchantReference\":\"" + REQ.merchantReference() + "\",\"amountPaise\":50000,\"currency\":\"INR\",\"status\":\"SUCCEEDED\",\"recovery\":\"NONE\"}")));
        var found = (LookupResult.Found) provider.lookup(REQ.merchantReference());
        assertThat(found.snapshot().status()).isEqualTo(ProviderStatus.SUCCEEDED);
        assertThat(found.snapshot().recovery()).isEqualTo(RecoveryEvidence.NONE);

        PROVIDER.stubFor(get("/sim/v1/payments/missing").willReturn(notFound()));
        assertThat(provider.lookup("missing")).isInstanceOf(LookupResult.NotFound.class);
        PROVIDER.stubFor(get("/sim/v1/payments/down").willReturn(serverError()));
        assertThat(provider.lookup("down")).isInstanceOf(LookupResult.Unavailable.class);
    }
}
```

**Step 3: Run** → FAIL (types missing).

**Step 4: Implement**

```java
package com.payshield.payment.provider;
public record ProviderPaymentRequest(String merchantReference, long amountPaise, String currency) {}
```

```java
package com.payshield.payment.provider;

import com.payshield.payment.state.ProviderStatus;

/** Initiation outcomes are deliberately three-valued: a timeout is NOT a failure. */
public sealed interface InitiationResult {
    record Accepted(String providerReference, ProviderStatus status) implements InitiationResult {}
    /** Provider definitively refused (4xx validation). Nothing was charged. */
    record Rejected(String reason) implements InitiationResult {}
    /** Timeout, IO error, 5xx, idempotency conflict: the provider MAY have accepted. Verify by lookup. */
    record Indeterminate(String reason) implements InitiationResult {}
}
```

```java
package com.payshield.payment.provider;

public sealed interface LookupResult {
    record Found(ProviderPaymentSnapshot snapshot) implements LookupResult {}
    record NotFound() implements LookupResult {}
    record Unavailable(String reason) implements LookupResult {}
}
```

```java
package com.payshield.payment.provider;
public enum RecoveryEvidence { NONE, REVERSED, REFUND_PENDING, REFUNDED }
```

```java
package com.payshield.payment.provider;

import com.payshield.payment.state.ProviderStatus;

/** Provider-reported facts. Internal domain types only; provider DTOs stay inside the adapter. */
public record ProviderPaymentSnapshot(String providerReference, String merchantReference, long amountPaise, String currency,
                                      ProviderStatus status, RecoveryEvidence recovery) {}
```

```java
package com.payshield.payment.provider;

public interface PaymentProvider {
    String name();
    InitiationResult initiate(ProviderPaymentRequest request, String idempotencyKey);
    LookupResult lookup(String merchantReference);
    /** Provider status feed for health probes: true when reachable and reporting UP. */
    ProbeResult probeHealth();
    ProbeResult probeMerchant();
    record ProbeResult(boolean ok, long latencyMs) {}
}
```

```java
package com.payshield.payment.provider;

import java.net.URI;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("payshield.provider.simupi")
public record SimUpiProperties(URI baseUrl, String apiKey, Duration connectTimeout, Duration readTimeout) {
    public SimUpiProperties {
        if (connectTimeout == null) connectTimeout = Duration.ofSeconds(1);
        if (readTimeout == null) readTimeout = Duration.ofSeconds(3);
    }
}
```

```java
package com.payshield.payment.provider;

import com.payshield.payment.state.ProviderStatus;
import java.net.http.HttpClient;
import org.slf4j.*;
import org.springframework.http.*;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.*;

@Component
public class SimUpiPaymentProvider implements PaymentProvider {
    private static final Logger log = LoggerFactory.getLogger(SimUpiPaymentProvider.class);
    record SimPaymentDto(String providerReference, String merchantReference, long amountPaise, String currency, String status, String recovery) {}
    private final RestClient client;

    SimUpiPaymentProvider(RestClient.Builder builder, SimUpiProperties props) {
        var http = HttpClient.newBuilder().connectTimeout(props.connectTimeout()).build();
        var factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(props.readTimeout());
        this.client = builder.baseUrl(props.baseUrl().toString()).requestFactory(factory)
            .defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + props.apiKey()).build();
    }

    @Override public String name() { return "simupi"; }

    @Override
    public InitiationResult initiate(ProviderPaymentRequest request, String idempotencyKey) {
        try {
            return client.post().uri("/sim/v1/payments").header("Idempotency-Key", idempotencyKey)
                .contentType(MediaType.APPLICATION_JSON).body(request)
                .exchange((req, res) -> {
                    int code = res.getStatusCode().value();
                    if (code == 200 || code == 201) {
                        var dto = res.bodyTo(SimPaymentDto.class);
                        return new InitiationResult.Accepted(dto.providerReference(), mapStatus(dto.status()));
                    }
                    if (code == 400 || code == 422) return new InitiationResult.Rejected("HTTP_" + code);
                    return new InitiationResult.Indeterminate("HTTP_" + code);
                });
        } catch (ResourceAccessException e) {
            log.warn("provider initiate indeterminate cause={}", e.getMostSpecificCause().getClass().getSimpleName());
            return new InitiationResult.Indeterminate("IO");
        }
    }

    @Override
    public LookupResult lookup(String merchantReference) {
        try {
            return client.get().uri("/sim/v1/payments/{ref}", merchantReference).exchange((req, res) -> {
                int code = res.getStatusCode().value();
                if (code == 200) {
                    var d = res.bodyTo(SimPaymentDto.class);
                    return new LookupResult.Found(new ProviderPaymentSnapshot(d.providerReference(), d.merchantReference(), d.amountPaise(),
                        d.currency(), mapStatus(d.status()), RecoveryEvidence.valueOf(d.recovery())));
                }
                return code == 404 ? new LookupResult.NotFound() : new LookupResult.Unavailable("HTTP_" + code);
            });
        } catch (ResourceAccessException e) {
            return new LookupResult.Unavailable("IO");
        }
    }

    @Override public ProbeResult probeHealth() { return probe("/sim/v1/health"); }
    @Override public ProbeResult probeMerchant() { return probe("/sim/v1/merchant/ping"); }

    private ProbeResult probe(String path) {
        long start = System.nanoTime();
        try {
            boolean ok = client.get().uri(path).exchange((req, res) -> res.getStatusCode().is2xxSuccessful());
            return new ProbeResult(ok, (System.nanoTime() - start) / 1_000_000);
        } catch (RestClientException e) {
            return new ProbeResult(false, (System.nanoTime() - start) / 1_000_000);
        }
    }

    static ProviderStatus mapStatus(String s) {
        return switch (s) {
            case "PENDING" -> ProviderStatus.PENDING;
            case "SUCCEEDED" -> ProviderStatus.SUCCEEDED;
            case "FAILED" -> ProviderStatus.FAILED;
            default -> ProviderStatus.UNKNOWN;     // never guess success
        };
    }
}
```

Add to `application.yml`:

```yaml
payshield:
  provider.simupi:
    base-url: ${SIM_BASE_URL:http://localhost:8090}
    api-key: ${SIM_API_KEY:}
    connect-timeout: 1s
    read-timeout: 3s
```

**Step 5: Run** → PASS (5). **Step 6: Commit** — `git add app/src && git commit -m "feat(payment): SimUPI adapter with bounded timeouts and three-valued initiation outcome"`

### Task 1.11: Orchestrated payment, state service, provider verification

**Files:**
- Create: `app/src/main/java/com/payshield/payment/{PaymentStateService.java,PaymentSettlement.java,PaymentOrchestrator.java,PaymentVerificationService.java,PaymentProperties.java,Cooldowns.java}`
- Modify: `app/src/main/java/com/payshield/payment/TopupApiController.java` (add `/pay`, `/status-check`)
- Create: `app/src/test/java/com/payshield/support/MutableClock.java`, `app/src/test/java/com/payshield/support/TestClockConfiguration.java`
- Modify: `app/src/test/java/com/payshield/support/IntegrationTest.java` (import `TestClockConfiguration`)
- Test: `app/src/test/java/com/payshield/payment/PaymentFlowIT.java`

**Step 1: Write the test clock**

```java
package com.payshield.support;

import java.time.*;

/** Controllable clock for ITs. Reset in @BeforeEach. */
public class MutableClock extends Clock {
    private volatile Instant now = Instant.now();
    public void reset() { now = Instant.now(); }
    public void advance(Duration d) { now = now.plus(d); }
    @Override public ZoneId getZone() { return ZoneOffset.UTC; }
    @Override public Clock withZone(ZoneId zone) { return this; }
    @Override public Instant instant() { return now; }
}
```

```java
package com.payshield.support;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.*;

@TestConfiguration(proxyBeanMethods = false)
public class TestClockConfiguration {
    @Bean @Primary MutableClock testClock() { return new MutableClock(); }
}
```

Update `IntegrationTest` to `@Import({TestcontainersConfiguration.class, TestClockConfiguration.class})`, add `@Autowired protected MutableClock clock;` to `IntegrationTestBase`, and call `clock.reset()` in its `@BeforeEach`.

**Step 2: Write the failing IT**

```java
package com.payshield.payment;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.jayway.jsonpath.JsonPath;
import com.payshield.support.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.*;

class PaymentFlowIT extends IntegrationTestBase {
    @Autowired MockMvc mvc; @Autowired JdbcClient jdbc;
    Fixtures fx; UUID customer; UUID wallet;

    @BeforeEach void setUp() { fx = new Fixtures(jdbc); customer = fx.customer("CUSTOMER"); wallet = fx.wallet(customer, 0); }

    String createIntent(long paise) throws Exception {
        var body = mvc.perform(post("/api/v1/topups").with(user(TestUsers.customer(customer))).with(csrf())
                .header("Idempotency-Key", UUID.randomUUID().toString()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"amountPaise\":" + paise + ",\"currency\":\"INR\"}"))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        return JsonPath.read(body, "$.id");
    }
    ResultActions pay(String intentId) throws Exception {
        return mvc.perform(post("/api/v1/topups/{id}/pay", intentId).with(user(TestUsers.customer(customer))).with(csrf())
            .header("Idempotency-Key", UUID.randomUUID().toString()).contentType(MediaType.APPLICATION_JSON).content("{\"acknowledgeRisk\":false}"));
    }
    ResultActions statusCheck(String intentId) throws Exception {
        return mvc.perform(post("/api/v1/topups/{id}/status-check", intentId).with(user(TestUsers.customer(customer))).with(csrf()));
    }
    void stubAccepted(String status) {
        PROVIDER.stubFor(post("/sim/v1/payments").willReturn(aResponse().withStatus(201).withHeader("Content-Type", "application/json")
            .withTransformers("response-template")
            .withBody("{\"providerReference\":\"SIM-{{randomValue length=8 type='ALPHANUMERIC' uppercase=true}}\",\"merchantReference\":\"{{jsonPath request.body '$.merchantReference'}}\",\"amountPaise\":{{jsonPath request.body '$.amountPaise'}},\"currency\":\"INR\",\"status\":\"" + status + "\",\"recovery\":\"NONE\"}")));
    }
    String attemptId(String intentId) {
        return jdbc.sql("select id::text from payment_attempts where intent_id = ?::uuid order by created_at desc limit 1").param(intentId).query(String.class).single();
    }
    void stubLookup(String attemptId, String status, long paise) {
        String ref = jdbc.sql("select provider_reference from payment_attempts where id = ?::uuid").param(attemptId).query(String.class).single();
        PROVIDER.stubFor(get("/sim/v1/payments/" + attemptId).willReturn(okJson(
            "{\"providerReference\":\"" + ref + "\",\"merchantReference\":\"" + attemptId + "\",\"amountPaise\":" + paise + ",\"currency\":\"INR\",\"status\":\"" + status + "\",\"recovery\":\"NONE\"}")));
    }

    @Test void normalTopUpCreditsExactlyOnce() throws Exception {
        stubAccepted("PENDING");
        String intent = createIntent(50_000);
        pay(intent).andExpect(status().isOk()).andExpect(jsonPath("$.view").value("PENDING"));
        String attempt = attemptId(intent);
        stubLookup(attempt, "SUCCEEDED", 50_000);
        clock.advance(Duration.ofSeconds(6));
        statusCheck(intent).andExpect(status().isOk()).andExpect(jsonPath("$.view").value("COMPLETED"));
        clock.advance(Duration.ofSeconds(6));
        statusCheck(intent).andExpect(jsonPath("$.view").value("COMPLETED"));      // repeat is harmless
        assertThat(fx.balance(wallet)).isEqualTo(50_000);
        assertThat(fx.entries(UUID.fromString(attempt), "CREDIT")).isEqualTo(1);
        PROVIDER.verify(1, postRequestedFor(urlEqualTo("/sim/v1/payments")).withHeader("Idempotency-Key", equalTo("ps-" + attempt)));
    }

    @Test void concurrentPayClicksInitiateOnce() throws Exception {
        stubAccepted("PENDING");
        String intent = createIntent(50_000);
        var start = new CountDownLatch(1);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 10; i++) pool.submit(() -> { start.await(); return pay(intent).andReturn(); });
            start.countDown();
        }
        PROVIDER.verify(1, postRequestedFor(urlEqualTo("/sim/v1/payments")));
        assertThat(jdbc.sql("select count(*) from payment_attempts where intent_id = ?::uuid").param(intent).query(Integer.class).single()).isEqualTo(1);
    }

    @Test void initiationTimeoutIsUnknownNotFailure() throws Exception {
        PROVIDER.stubFor(post("/sim/v1/payments").willReturn(aResponse().withStatus(201).withFixedDelay(5_000)));
        String intent = createIntent(50_000);
        pay(intent).andExpect(jsonPath("$.view").value("VERIFYING"))
                   .andExpect(jsonPath("$.message").value("Payment status is being verified. Do not retry this top-up yet."))
                   .andExpect(jsonPath("$.canPay").value(false));
        assertThat(jdbc.sql("select provider_status from payment_attempts where intent_id = ?::uuid").param(intent).query(String.class).single()).isEqualTo("UNKNOWN");
    }

    @Test void providerNotFoundAfterTimeoutReinitiatesWithSameKey() throws Exception {
        PROVIDER.stubFor(post("/sim/v1/payments").willReturn(aResponse().withStatus(503)));
        String intent = createIntent(50_000);
        pay(intent);
        String attempt = attemptId(intent);
        PROVIDER.stubFor(get("/sim/v1/payments/" + attempt).willReturn(notFound()));
        stubAccepted("PENDING");
        clock.advance(Duration.ofSeconds(11));
        statusCheck(intent).andExpect(jsonPath("$.view").value("PENDING"));
        PROVIDER.verify(2, postRequestedFor(urlEqualTo("/sim/v1/payments")).withHeader("Idempotency-Key", equalTo("ps-" + attempt)));
    }

    @Test void rejectedInitiationAllowsANewAttempt() throws Exception {
        PROVIDER.stubFor(post("/sim/v1/payments").willReturn(aResponse().withStatus(400)));
        String intent = createIntent(50_000);
        pay(intent).andExpect(jsonPath("$.view").value("FAILED")).andExpect(jsonPath("$.canPay").value(true));
        stubAccepted("PENDING");
        pay(intent).andExpect(jsonPath("$.view").value("PENDING"));
        assertThat(jdbc.sql("select count(*) from payment_attempts where intent_id = ?::uuid").param(intent).query(Integer.class).single()).isEqualTo(2);
    }

    @Test void statusCheckCooldownIs429WithRetryAfter() throws Exception {
        stubAccepted("PENDING");
        String intent = createIntent(50_000);
        pay(intent);
        stubLookup(attemptId(intent), "PENDING", 50_000);
        statusCheck(intent).andExpect(status().isOk());
        statusCheck(intent).andExpect(status().isTooManyRequests()).andExpect(header().exists("Retry-After"))
            .andExpect(jsonPath("$.code").value("STATUS_CHECK_TOO_SOON"));
    }

    @Test void lookupWithWrongAmountIsQuarantinedNotCredited() throws Exception {
        stubAccepted("PENDING");
        String intent = createIntent(50_000);
        pay(intent);
        stubLookup(attemptId(intent), "SUCCEEDED", 60_000);
        statusCheck(intent).andExpect(jsonPath("$.view").value("UNDER_REVIEW"));
        assertThat(fx.balance(wallet)).isZero();
    }
}
```

Enable WireMock response templating for the shared server: in `IntegrationTestBase`, use `wireMockConfig().dynamicPort().globalTemplating(false).extensions(new com.github.tomakehurst.wiremock.extension.responsetemplating.ResponseTemplateTransformer(false))`. If the WireMock 3.13 API differs, use `wireMockConfig().dynamicPort()`, since local response templating is enabled by default in WireMock 3, and keep `.withTransformers("response-template")`.

**Step 3: Run** → FAIL (404 on `/pay`).

**Step 4: Implement**

```java
package com.payshield.payment;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("payshield.payment")
public record PaymentProperties(String provider, Duration confirmationDeadline, Duration statusCheckCooldown,
                                Duration unknownRecheck, Duration notFoundGrace) {
    public PaymentProperties {
        if (provider == null) provider = "simupi";
        if (confirmationDeadline == null) confirmationDeadline = Duration.ofSeconds(60);
        if (statusCheckCooldown == null) statusCheckCooldown = Duration.ofSeconds(5);
        if (unknownRecheck == null) unknownRecheck = Duration.ofSeconds(5);
        if (notFoundGrace == null) notFoundGrace = Duration.ofSeconds(10);
    }
}
```

```java
package com.payshield.payment;

import com.payshield.common.error.*;
import java.time.*;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Per-key cooldown (single instance MVP; multi-instance would need a DB/Redis-backed limiter). */
public final class Cooldowns {
    private final ConcurrentHashMap<UUID, Instant> last = new ConcurrentHashMap<>();
    private final Duration window; private final ErrorCode code;
    public Cooldowns(Duration window, ErrorCode code) { this.window = window; this.code = code; }

    public void acquire(UUID key, Instant now) {
        last.compute(key, (k, prev) -> {
            if (prev != null && now.isBefore(prev.plus(window)))
                throw new PayShieldException(code, "Please wait a few seconds before trying again.", Duration.between(now, prev.plus(window)));
            return now;
        });
    }
}
```

```java
package com.payshield.payment;

import com.payshield.common.audit.*;
import com.payshield.payment.provider.*;
import com.payshield.payment.state.*;
import java.time.Clock;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** The ONLY writer of provider/recovery state on attempts. Every method: lock intent → attempt. */
@Service
public class PaymentStateService {
    public record ApplyResult(TransitionResult transition, boolean quarantined, boolean creditDue) {}
    private final PaymentLocks locks; private final PaymentProperties props; private final AuditLog audit; private final Clock clock;

    PaymentStateService(PaymentLocks locks, PaymentProperties props, AuditLog audit, Clock clock) {
        this.locks = locks; this.props = props; this.audit = audit; this.clock = clock;
    }

    @Transactional
    public void recordInitiation(UUID attemptId, InitiationResult result) {
        var locked = locks.lockAttempt(attemptId); var a = locked.attempt(); var now = clock.instant();
        switch (result) {
            case InitiationResult.Accepted acc -> {
                a.accepted(acc.providerReference(), now, now.plus(props.confirmationDeadline()));
                a.applyProviderStatus(acc.status() == ProviderStatus.UNKNOWN ? ProviderStatus.INITIATED : acc.status(), now);
                audit.record("payment_attempt", attemptId, Actor.provider(a.getProvider()), "INITIATION_ACCEPTED", Map.of("providerStatus", a.getProviderStatus().name()));
            }
            case InitiationResult.Rejected rej -> {
                a.rejected(now); locked.intent().reopen(now);
                audit.record("payment_attempt", attemptId, Actor.provider(a.getProvider()), "INITIATION_REJECTED", Map.of("reason", rej.reason()));
            }
            case InitiationResult.Indeterminate ind -> {
                a.indeterminate(now, now.plus(props.unknownRecheck()));
                audit.record("payment_attempt", attemptId, Actor.SYSTEM, "INITIATION_INDETERMINATE", Map.of("reason", ind.reason()));
            }
        }
    }

    /** Applies VERIFIED provider evidence (signed webhook or authenticated lookup). */
    @Transactional
    public ApplyResult applySnapshot(UUID attemptId, ProviderPaymentSnapshot snap, String source) {
        var locked = locks.lockAttempt(attemptId); var a = locked.attempt(); var now = clock.instant();
        var mismatch = mismatch(a, snap);
        if (mismatch != null) {
            a.escalate(now);
            audit.record("payment_attempt", attemptId, Actor.provider(a.getProvider()), "PROVIDER_DATA_MISMATCH", Map.of("field", mismatch, "source", source));
            return new ApplyResult(TransitionResult.NO_OP, true, false);
        }
        if (a.getProviderReference() == null) a.bindProviderReference(snap.providerReference());
        var t = a.applyProviderStatus(snap.status(), now);
        switch (t) {
            case APPLIED -> audit.record("payment_attempt", attemptId, Actor.provider(a.getProvider()), "PROVIDER_STATUS_" + snap.status(), Map.of("source", source));
            case CONFLICT -> { a.escalate(now); audit.record("payment_attempt", attemptId, Actor.provider(a.getProvider()), "PROVIDER_STATUS_CONFLICT",
                                                             Map.of("current", a.getProviderStatus().name(), "reported", snap.status().name(), "source", source)); }
            case REJECTED_REGRESSION -> audit.record("payment_attempt", attemptId, Actor.provider(a.getProvider()), "STALE_STATUS_IGNORED",
                                                     Map.of("current", a.getProviderStatus().name(), "reported", snap.status().name(), "source", source));
            case NO_OP -> {}
        }
        if (t == TransitionResult.APPLIED && snap.status() == ProviderStatus.FAILED) locked.intent().reopen(now);
        // Recovery evidence (reversal/refund) is applied in Task 3.4.
        return new ApplyResult(t, false, a.isCreditEligible());
    }

    @Transactional
    public void markCreditFailed(UUID attemptId, String reason) {
        var a = locks.lockAttempt(attemptId).attempt(); var now = clock.instant();
        a.markCreditException(now, now.plus(props.unknownRecheck()));
        audit.record("payment_attempt", attemptId, Actor.SYSTEM, "WALLET_CREDIT_FAILED", Map.of("reason", reason));
    }

    private static String mismatch(PaymentAttempt a, ProviderPaymentSnapshot s) {
        if (!a.getId().toString().equals(s.merchantReference())) return "merchantReference";
        if (a.getAmountPaise() != s.amountPaise()) return "amountPaise";
        if (!a.getCurrency().equals(s.currency())) return "currency";
        if (a.getProviderReference() != null && !a.getProviderReference().equals(s.providerReference())) return "providerReference";
        return null;
    }
}
```

```java
package com.payshield.payment;

import com.payshield.payment.provider.ProviderPaymentSnapshot;
import com.payshield.wallet.WalletCreditService;
import java.util.UUID;
import org.slf4j.*;
import org.springframework.stereotype.Service;

/** State commit and wallet credit are SEPARATE transactions: a credit failure stays visible for reconciliation. */
@Service
public class PaymentSettlement {
    private static final Logger log = LoggerFactory.getLogger(PaymentSettlement.class);
    private final PaymentStateService state; private final WalletCreditService credit;
    PaymentSettlement(PaymentStateService state, WalletCreditService credit) { this.state = state; this.credit = credit; }

    public PaymentStateService.ApplyResult settle(UUID attemptId, ProviderPaymentSnapshot snapshot, String source) {
        var result = state.applySnapshot(attemptId, snapshot, source);
        if (result.creditDue()) creditSafely(attemptId);
        return result;
    }

    public void creditSafely(UUID attemptId) {
        try {
            credit.creditVerifiedAttempt(attemptId);
        } catch (RuntimeException e) {
            log.warn("wallet credit failed attempt={} error={}", attemptId, e.getClass().getSimpleName());
            state.markCreditFailed(attemptId, e.getClass().getSimpleName());
        }
    }
}
```

```java
package com.payshield.payment;

import com.payshield.common.audit.*;
import com.payshield.common.error.*;
import com.payshield.payment.provider.*;
import java.time.Clock;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class PaymentOrchestrator {
    record Prepared(UUID attemptId, String idempotencyKey, long amountPaise, boolean initiate) {}
    private final TopupIntentRepository intents; private final PaymentAttemptRepository attempts; private final PaymentProvider provider;
    private final PaymentStateService state; private final TransactionTemplate tx; private final AuditLog audit; private final Clock clock;

    PaymentOrchestrator(TopupIntentRepository intents, PaymentAttemptRepository attempts, PaymentProvider provider, PaymentStateService state,
                        TransactionTemplate tx, AuditLog audit, Clock clock) {
        this.intents = intents; this.attempts = attempts; this.provider = provider; this.state = state; this.tx = tx; this.audit = audit; this.clock = clock;
    }

    /** Phase B: short locked tx → network call with NO locks held → short tx to persist the outcome. */
    public void pay(UUID customerId, UUID intentId, boolean acknowledgeRisk) {
        var prepared = tx.execute(s -> prepare(customerId, intentId, acknowledgeRisk));
        if (!prepared.initiate()) return;                                  // concurrent click: existing attempt returned as-is
        var result = provider.initiate(new ProviderPaymentRequest(prepared.attemptId().toString(), prepared.amountPaise(), "INR"), prepared.idempotencyKey());
        state.recordInitiation(prepared.attemptId(), result);
    }

    private Prepared prepare(UUID customerId, UUID intentId, boolean acknowledgeRisk) {
        var intent = intents.findByIdAndCustomerIdForUpdate(intentId, customerId).orElseThrow(PayShieldException::notFound);
        var live = attempts.findLiveByIntentId(intentId);
        if (live.isPresent()) return new Prepared(live.get().getId(), live.get().getIdempotencyKey(), live.get().getAmountPaise(), false);
        var now = clock.instant();
        if (!intent.isPayable(now)) throw new PayShieldException(ErrorCode.INTENT_NOT_PAYABLE, "This top-up can no longer be paid.");
        UUID assessmentId = null;                                          // Task 2.10 replaces this line with the risk gate
        var attempt = attempts.saveAndFlush(PaymentAttempt.start(intent, assessmentId, provider.name(), now));
        intent.markPaying(now);
        audit.record("payment_attempt", attempt.getId(), Actor.customer(customerId), "ATTEMPT_CREATED", Map.of("intentId", intentId.toString()));
        return new Prepared(attempt.getId(), attempt.getIdempotencyKey(), attempt.getAmountPaise(), true);
    }
}
```

```java
package com.payshield.payment;

import com.payshield.payment.provider.*;
import com.payshield.payment.state.ProviderStatus;
import java.time.Clock;
import java.util.*;
import org.springframework.stereotype.Service;

/** Authoritative status retrieval used by the customer "Check status" action and by reconciliation. */
@Service
public class PaymentVerificationService {
    public enum Outcome { UPDATED, REINITIATED, PROVIDER_UNAVAILABLE, NO_CHANGE }
    private final PaymentAttemptRepository attempts; private final PaymentProvider provider; private final PaymentSettlement settlement;
    private final PaymentStateService state; private final PaymentProperties props; private final Clock clock;

    PaymentVerificationService(PaymentAttemptRepository attempts, PaymentProvider provider, PaymentSettlement settlement,
                               PaymentStateService state, PaymentProperties props, Clock clock) {
        this.attempts = attempts; this.provider = provider; this.settlement = settlement; this.state = state; this.props = props; this.clock = clock;
    }

    /** Never called inside a transaction: performs HTTP. */
    public Outcome verify(UUID attemptId) {
        var a = attempts.findById(attemptId).orElseThrow();
        if (a.getWalletStatus() == com.payshield.payment.state.WalletStatus.CREDIT_EXCEPTION && a.isCreditEligible()) {
            settlement.creditSafely(attemptId); return Outcome.UPDATED;    // provider already verified; only the credit is outstanding
        }
        return switch (provider.lookup(a.getId().toString())) {
            case LookupResult.Found f -> { settlement.settle(attemptId, f.snapshot(), "LOOKUP"); yield Outcome.UPDATED; }
            case LookupResult.NotFound nf -> reinitiateIfSafe(a);
            case LookupResult.Unavailable u -> Outcome.PROVIDER_UNAVAILABLE;
        };
    }

    /** Provider has no record → it never accepted. Re-sending with the SAME key is safe (provider-side idempotency). */
    private Outcome reinitiateIfSafe(PaymentAttempt a) {
        boolean neverConfirmed = EnumSet.of(ProviderStatus.NOT_STARTED, ProviderStatus.INITIATED, ProviderStatus.UNKNOWN).contains(a.getProviderStatus());
        boolean graceElapsed = clock.instant().isAfter(a.getCreatedAt().plus(props.notFoundGrace()));
        if (!neverConfirmed || !graceElapsed) return Outcome.NO_CHANGE;
        state.recordInitiation(a.getId(), provider.initiate(new ProviderPaymentRequest(a.getId().toString(), a.getAmountPaise(), a.getCurrency()), a.getIdempotencyKey()));
        return Outcome.REINITIATED;
    }
}
```

Add to `TopupApiController`:

```java
    record PayRequest(boolean acknowledgeRisk) {}

    @PostMapping("/{id}/pay")
    TopupViews.TopupView pay(@AuthenticationPrincipal CustomerPrincipal me, @PathVariable UUID id,
                             @RequestHeader(name = "Idempotency-Key", required = false) String key,
                             @RequestBody(required = false) PayRequest body) {
        IdempotencyKeys.require(key);      // dedupe itself is per-intent (one live attempt), the header keeps the API contract uniform
        orchestrator.pay(me.id(), id, body != null && body.acknowledgeRisk());
        return topups.get(me.id(), id);
    }

    @PostMapping("/{id}/status-check")
    TopupViews.TopupView statusCheck(@AuthenticationPrincipal CustomerPrincipal me, @PathVariable UUID id) {
        topups.get(me.id(), id);                                       // ownership check (404)
        statusChecks.acquire(id, clock.instant());
        attempts.findLiveByIntentId(id).ifPresent(a -> verification.verify(a.getId()));
        return topups.get(me.id(), id);
    }
```

(Inject `PaymentOrchestrator orchestrator`, `PaymentVerificationService verification`, `PaymentAttemptRepository attempts`, `Clock clock`, and build `statusChecks = new Cooldowns(paymentProperties.statusCheckCooldown(), ErrorCode.STATUS_CHECK_TOO_SOON)` in the constructor.)

**Step 5: Run** → PASS (7). Rerun everything: `.\mvnw.cmd -pl app -am verify` → `BUILD SUCCESS`.

**Step 6: Commit** — `git add app/src && git commit -m "feat(payment): lock-free-network orchestration, verified settlement and safe re-initiation"`

### Task 1.12: Screen 1 (wallet) and top-up page v1

**Files:**
- Create: `app/src/main/java/com/payshield/web/{WalletPageController.java,TopupPageController.java}`
- Delete: `app/src/main/java/com/payshield/web/PlaceholderControllers.java` (keep the admin placeholder until Task 3.9: move its method into `AdminPlaceholderController.java`)
- Create: `app/src/main/resources/templates/wallet.html`, `app/src/main/resources/templates/topup.html`
- Create: `app/src/main/resources/static/js/wallet.js`, `app/src/main/resources/static/js/topup.js`
- Test: `app/src/test/java/com/payshield/web/CustomerPagesIT.java`

**Step 1: Write the failing IT**

```java
package com.payshield.web;

import static org.hamcrest.Matchers.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.payshield.support.*;
import java.util.UUID;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;

class CustomerPagesIT extends IntegrationTestBase {
    @Autowired MockMvc mvc; @Autowired JdbcClient jdbc;
    Fixtures fx;
    @BeforeEach void setUp() { fx = new Fixtures(jdbc); }

    @Test void walletPageShowsIndianFormattedBalanceFormAndEmptyHistory() throws Exception {
        UUID c = fx.customer("CUSTOMER"); fx.wallet(c, 12_000_000);
        mvc.perform(get("/wallet").with(user(TestUsers.customer(c))))
           .andExpect(status().isOk())
           .andExpect(content().string(containsString("₹1,20,000.00")))
           .andExpect(content().string(containsString("data-testid=\"topup-form\"")))
           .andExpect(content().string(containsString("No top-ups yet")))
           .andExpect(content().string(not(containsString("<script>"))))       // CSP: no inline scripts
           .andExpect(content().string(not(containsString("style=\""))));
    }

    @Test void topupPageShowsPayButtonOnlyWhenPayable() throws Exception {
        UUID c = fx.customer("CUSTOMER"); UUID w = fx.wallet(c, 0); UUID i = fx.intent(c, w, 50_000, "OPEN");
        mvc.perform(get("/topups/{id}", i).with(user(TestUsers.customer(c))))
           .andExpect(status().isOk()).andExpect(content().string(containsString("data-testid=\"pay-button\"")));
        fx.attempt(i, w, 50_000, "UNKNOWN", "NOT_CREDITED");
        mvc.perform(get("/topups/{id}", i).with(user(TestUsers.customer(c))))
           .andExpect(content().string(not(containsString("data-testid=\"pay-button\""))))
           .andExpect(content().string(containsString("Do not retry this top-up yet.")));
    }

    @Test void otherCustomersTopupIs404() throws Exception {
        UUID c = fx.customer("CUSTOMER"); UUID w = fx.wallet(c, 0); UUID i = fx.intent(c, w, 50_000, "OPEN");
        mvc.perform(get("/topups/{id}", i).with(user(TestUsers.customer()))).andExpect(status().isNotFound());
    }
}
```

**Step 2: Run** → FAIL (404 on `/wallet`).

**Step 3: Implement controllers**

```java
package com.payshield.web;

import com.payshield.identity.CustomerPrincipal;
import com.payshield.payment.*;
import com.payshield.wallet.WalletQueryService;
import java.time.Clock;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;

@Controller
class WalletPageController {
    private final WalletQueryService wallets; private final TopupIntentRepository intents; private final PaymentAttemptRepository attempts;
    private final PayShieldTopupProperties props; private final Clock clock;
    WalletPageController(WalletQueryService wallets, TopupIntentRepository intents, PaymentAttemptRepository attempts, PayShieldTopupProperties props, Clock clock) {
        this.wallets = wallets; this.intents = intents; this.attempts = attempts; this.props = props; this.clock = clock;
    }

    @GetMapping("/wallet")
    String wallet(@AuthenticationPrincipal CustomerPrincipal me, Model model) {
        var now = clock.instant();
        model.addAttribute("wallet", wallets.balance(me.id()));
        model.addAttribute("topups", intents.findTop10ByCustomerIdOrderByCreatedAtDesc(me.id()).stream()
            .map(i -> TopupViews.of(i, attempts.findFirstByIntentIdOrderByCreatedAtDesc(i.getId()).orElse(null), now)).toList());
        model.addAttribute("minPaise", props.minPaise());
        model.addAttribute("maxPaise", props.maxPaise());
        return "wallet";
    }
}
```

```java
package com.payshield.web;

import com.payshield.identity.CustomerPrincipal;
import com.payshield.payment.TopupService;
import java.util.UUID;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;

@Controller
class TopupPageController {
    private final TopupService topups;
    TopupPageController(TopupService topups) { this.topups = topups; }

    @GetMapping("/topups/{id}")
    String topup(@AuthenticationPrincipal CustomerPrincipal me, @PathVariable UUID id, Model model) {
        model.addAttribute("topup", topups.get(me.id(), id));   // PayShieldException NOT_FOUND → 404 page (see note)
        return "topup";
    }
}
```

> Page 404s: `ApiExceptionHandler` is a `@RestControllerAdvice`, so for HTML pages add a `@ControllerAdvice(annotations = Controller.class)` method in `web/PageExceptionAdvice.java`. It maps `PayShieldException` with `NOT_FOUND` to `ResponseEntity` status 404 and view `error/404`. Create `templates/error/404.html` and `templates/error/500.html` with the layout: a card with an icon, a plain sentence and a "Back to wallet" link.

**Step 4: Write `templates/wallet.html`**

```html
<!DOCTYPE html>
<html lang="en" xmlns:th="http://www.thymeleaf.org"
      th:replace="~{fragments/layout :: page(title='Wallet', main=~{::main}, shell='customer')}">
<body>
<main id="main" class="ps-stack">
  <section class="ps-card" aria-labelledby="balance-label">
    <p id="balance-label" class="ps-eyebrow">Wallet balance</p>
    <p class="ps-balance ps-amount" data-testid="wallet-balance" th:text="${wallet.balanceFormatted}">₹0.00</p>
  </section>

  <section class="ps-card" aria-labelledby="topup-title">
    <h1 id="topup-title" class="ps-card-title">Add money</h1>
    <form id="topup-form" data-testid="topup-form" novalidate th:attr="data-min-paise=${minPaise},data-max-paise=${maxPaise}">
      <label for="amount" class="form-label">Amount</label>
      <div class="input-group input-group-lg has-validation">
        <span class="input-group-text" aria-hidden="true">₹</span>
        <input id="amount" name="amount" class="form-control ps-amount" inputmode="decimal" autocomplete="off" required
               aria-describedby="amount-help amount-error" placeholder="500">
        <div id="amount-error" class="invalid-feedback" role="alert"></div>
      </div>
      <div id="amount-help" class="form-text" th:text="|Between ${@fmt.inr(minPaise)} and ${@fmt.inr(maxPaise)}.|">Between ₹1.00 and ₹10,000.00.</div>
      <div class="ps-chips" role="group" aria-label="Quick amounts">
        <button type="button" class="btn btn-outline-secondary btn-sm" data-amount="100">₹100</button>
        <button type="button" class="btn btn-outline-secondary btn-sm" data-amount="200">₹200</button>
        <button type="button" class="btn btn-outline-secondary btn-sm" data-amount="500">₹500</button>
        <button type="button" class="btn btn-outline-secondary btn-sm" data-amount="1000">₹1,000</button>
      </div>
      <div class="ps-row mb-3">
        <span class="text-secondary"><i class="bi bi-phone" aria-hidden="true"></i> Payment method: UPI</span>
        <span class="ps-pill ps-pill--neutral">Simulation</span>
      </div>
      <button type="submit" class="btn btn-primary btn-lg w-100" data-testid="check-health">
        <span class="spinner-border spinner-border-sm me-2" aria-hidden="true" hidden></span>
        <span data-label>Check payment health</span>
      </button>
      <div id="form-error" class="ps-banner ps-banner--danger mt-3" role="alert" hidden><i class="bi bi-exclamation-octagon" aria-hidden="true"></i><p></p></div>
    </form>
  </section>

  <section class="ps-card" aria-labelledby="history-title">
    <h2 id="history-title" class="ps-card-title">Recent top-ups</h2>
    <div th:if="${#lists.isEmpty(topups)}" th:replace="~{fragments/components :: empty('bi-receipt', 'No top-ups yet. Your payments will appear here.')}"></div>
    <ul th:unless="${#lists.isEmpty(topups)}" class="ps-list">
      <li th:each="t : ${topups}">
        <a class="ps-list-item" th:href="@{/topups/{id}(id=${t.id})}">
          <span><span class="ps-amount" th:text="${t.amountFormatted}">₹500.00</span>
                <small th:text="${@fmt.dateTime(t.createdAt)}">27 Nov 2026, 14:05 IST</small></span>
          <span th:replace="~{fragments/components :: statusPill(${t.view})}"></span>
        </a>
      </li>
    </ul>
  </section>
  <script type="module" th:src="@{/js/wallet.js}"></script>
</main>
</body>
</html>
```

**Step 5: Write `templates/topup.html` (v1: pay + status; Task 2.11 inserts the risk card, Task 3.8 the timeline)**

```html
<!DOCTYPE html>
<html lang="en" xmlns:th="http://www.thymeleaf.org"
      th:replace="~{fragments/layout :: page(title='Top-up', main=~{::main}, shell='customer')}">
<body>
<main id="main" class="ps-stack" th:attr="data-intent-id=${topup.id},data-view=${topup.view}">
  <a th:href="@{/wallet}" class="text-decoration-none"><i class="bi bi-arrow-left" aria-hidden="true"></i> Wallet</a>

  <section class="ps-card" aria-labelledby="topup-title">
    <div class="ps-row">
      <h1 id="topup-title" class="mb-0">Top-up <span class="ps-amount" th:text="${topup.amountFormatted}">₹500.00</span></h1>
      <span th:replace="~{fragments/components :: statusPill(${topup.view})}"></span>
    </div>
    <p class="mt-3 mb-0" data-testid="status-message" th:text="${topup.message}" aria-live="polite">Ready to pay</p>

    <dl class="mt-3 mb-0" th:if="${topup.attempt != null}">
      <dt class="ps-eyebrow">Reference</dt>
      <dd th:if="${topup.attempt.providerReference != null}" th:replace="~{fragments/components :: ref(${topup.attempt.providerReference})}"></dd>
      <dd th:if="${topup.attempt.providerReference == null}" class="text-secondary">Not assigned yet</dd>
    </dl>
  </section>

  <section class="ps-card" th:if="${topup.canPay}">
    <!-- Task 2.11 renders the risk assessment card above this button -->
    <button type="button" class="btn btn-primary btn-lg w-100" data-testid="pay-button" id="pay-button">
      <span class="spinner-border spinner-border-sm me-2" aria-hidden="true" hidden></span>
      <span data-label th:text="|Pay ${topup.amountFormatted}|">Pay ₹500.00</span></button>
  </section>

  <section class="ps-card" th:unless="${topup.canPay or topup.view.name() == 'COMPLETED' or topup.view.name() == 'EXPIRED'}">
    <div class="ps-banner ps-banner--pending mb-3"><i class="bi bi-shield-exclamation" aria-hidden="true"></i>
      <p>Do not pay again for this top-up until the status is verified.</p></div>
    <button type="button" class="btn btn-outline-secondary w-100" id="check-status" data-testid="check-status">
      <span class="spinner-border spinner-border-sm me-2" aria-hidden="true" hidden></span><span data-label>Check status</span></button>
  </section>

  <div id="page-error" class="ps-banner ps-banner--danger" role="alert" hidden><i class="bi bi-exclamation-octagon" aria-hidden="true"></i><p></p></div>
  <script type="module" th:src="@{/js/topup.js}"></script>
</main>
</body>
</html>
```

**Step 6: Write page scripts**

```js
// static/js/ui.js — small shared UI helpers
export function busy(button, on) {
  button.disabled = on;
  button.setAttribute('aria-busy', String(on));
  button.querySelector('.spinner-border')?.toggleAttribute('hidden', !on);
}
export function showError(container, message) {
  container.querySelector('p').textContent = message;
  container.hidden = false;
}
```

```js
// static/js/wallet.js
import { api, newIdempotencyKey } from './api.js';
import { rupeesToPaise } from './money.js';
import { busy, showError } from './ui.js';

const form = document.getElementById('topup-form');
const input = document.getElementById('amount');
const error = document.getElementById('amount-error');
const submit = form?.querySelector('[type="submit"]');
const keys = new Map();   // amount → Idempotency-Key, so a retried submit never creates a 2nd intent

form?.querySelectorAll('[data-amount]').forEach((chip) => chip.addEventListener('click', () => {
  input.value = chip.dataset.amount; input.classList.remove('is-invalid'); input.focus();
}));

form?.addEventListener('submit', async (e) => {
  e.preventDefault();
  const paise = rupeesToPaise(input.value);
  const min = Number(form.dataset.minPaise), max = Number(form.dataset.maxPaise);
  if (paise === null || paise < min || paise > max) {
    error.textContent = 'Enter an amount between ₹1 and ₹10,000 (up to 2 decimals).';
    input.classList.add('is-invalid'); input.focus(); return;
  }
  input.classList.remove('is-invalid');
  if (!keys.has(paise)) keys.set(paise, newIdempotencyKey());
  busy(submit, true);
  try {
    const intent = await api('/api/v1/topups', { method: 'POST', body: { amountPaise: paise, currency: 'INR' }, idempotencyKey: keys.get(paise) });
    location.assign(`/topups/${intent.id}`);
  } catch (err) {
    showError(document.getElementById('form-error'), err.message);
    busy(submit, false);
  }
});
```

```js
// static/js/topup.js — v1: pay, manual status check, light polling (reload when the server-side view changes)
import { api, newIdempotencyKey } from './api.js';
import { busy, showError } from './ui.js';

const main = document.getElementById('main');
const intentId = main.dataset.intentId;
const pageError = document.getElementById('page-error');
const TERMINAL = new Set(['COMPLETED', 'FAILED', 'REFUNDED', 'REVERSED', 'EXPIRED', 'AWAITING_PAYMENT']);
const payKey = newIdempotencyKey();

document.getElementById('pay-button')?.addEventListener('click', async (e) => {
  const btn = e.currentTarget; busy(btn, true);
  try {
    await api(`/api/v1/topups/${intentId}/pay`, { method: 'POST', body: { acknowledgeRisk: false }, idempotencyKey: payKey });
    location.reload();
  } catch (err) { showError(pageError, err.message); busy(btn, false); }
});

document.getElementById('check-status')?.addEventListener('click', async (e) => {
  const btn = e.currentTarget; busy(btn, true);
  try {
    const view = await api(`/api/v1/topups/${intentId}/status-check`, { method: 'POST' });
    if (view.view !== main.dataset.view) location.reload();
  } catch (err) { showError(pageError, err.message); }
  finally { busy(btn, false); }
});

// Poll GET (cheap, DB only) with backoff 3s → 10s while unresolved; never re-initiates anything.
let delay = 3000;
async function poll() {
  if (TERMINAL.has(main.dataset.view) || document.hidden) { setTimeout(poll, delay); return; }
  try {
    const view = await api(`/api/v1/topups/${intentId}`);
    if (view.view !== main.dataset.view) { location.reload(); return; }
  } catch { /* transient: keep polling */ }
  delay = Math.min(delay * 1.5, 10000);
  setTimeout(poll, delay);
}
setTimeout(poll, delay);
```

**Step 7: Run** — `... '-Dit.test=CustomerPagesIT'` → PASS (3).

**Step 8: Commit** — `git add app/src && git commit -m "feat(ui): Screen 1 wallet top-up and top-up status page v1"`

### Task 1.13: Week-1 checkpoint (manual end-to-end)

**Step 1: Full build** — `.\mvnw.cmd clean verify` → `BUILD SUCCESS`; record test counts.

**Step 2: Run the stack locally**

```powershell
docker compose up -d postgres
. .\scripts\dev-env.ps1
.\mvnw.cmd -q install '-DskipTests'
Start-Process powershell -ArgumentList '-NoExit', '-Command', '. .\scripts\dev-env.ps1; .\mvnw.cmd -pl simulator spring-boot:run'
.\mvnw.cmd -pl app spring-boot:run '-Dspring-boot.run.profiles=demo'
```

**Step 3: Manual script (use `playwright-cli` to capture screenshots into `docs/screens/week1/`)**

1. Open `http://localhost:8080`, sign in as `customer@payshield.test`, and check you land on `/wallet` with balance ₹0.00 and the empty state.
2. Enter `500`, click **Check payment health**, and check you land on `/topups/{id}` with **Pay ₹500.00**.
3. Click Pay. The status shows **Pending**. Wait 3 s, then click **Check status**. Expected: **Completed**.
4. Go back to the wallet: balance ₹500.00 and history shows a Completed pill.
5. Check the database: `docker compose exec postgres psql -U payshield -d payshield -c "select entry_type, amount_paise, balance_after_paise from wallet_entries"` → one CREDIT row of 50000.

**Step 4: Commit screenshots** — `git add docs/screens && git commit -m "docs: week-1 checkpoint screenshots"`

---

## Phase 2 — Week 2: fault injection, telemetry, ML pipeline, risk warning (Screen 2)

**Week-2 deliverable (spec §21):** a reproducible model plus a working risk-warning screen. Sequence: simulator faults → chaos engine → shared feature code → dataset → training/calibration → serving predictor → telemetry → risk API → payment gate → UI.

### Task 2.1: Simulator magic-amount scenarios (D4 layer 2)

**Files:**
- Modify: `simulator/src/main/java/com/payshield/simulator/scenario/{Scenario.java,ScenarioEngine.java}`
- Modify: `simulator/src/main/java/com/payshield/simulator/api/PaymentsController.java`
- Modify: `simulator/src/main/java/com/payshield/simulator/config/SimProperties.java` (add `timeoutSleep`, `longPending`, `recoveryDelay`)
- Test: `simulator/src/test/java/com/payshield/simulator/scenario/ScenarioTest.java`, `simulator/src/test/java/com/payshield/simulator/ScenarioFlowTest.java`

**Step 1: Write the failing unit test**

```java
package com.payshield.simulator.scenario;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class ScenarioTest {
    @ParameterizedTest
    @CsvSource({
        "50000, HEALTHY", "50001, CALLBACK_LOST", "50002, CALLBACK_DUPLICATE", "50003, CALLBACK_OUT_OF_ORDER",
        "50004, PENDING_LONG", "50005, TIMEOUT_AFTER_ACCEPT", "50006, TIMEOUT_BEFORE_ACCEPT", "50007, FINAL_FAILURE",
        "50008, SUCCESS_THEN_REVERSAL", "50009, REFUND_AFTER_SUCCESS", "50010, AMOUNT_MISMATCH", "50011, BAD_SIGNATURE",
        "50012, HEALTHY", "50099, HEALTHY"
    })
    void paisePartSelectsScenario(long amountPaise, Scenario expected) {
        assertThat(Scenario.fromAmount(amountPaise)).isEqualTo(expected);
    }
}
```

**Step 2: Write the failing flow test** (same harness as `HealthyFlowTest`; extract the shared parts into `simulator/src/test/java/com/payshield/simulator/SimulatorTestBase.java`, which holds the WireMock receiver, `create(...)`, `lookup(...)`, `webhooks()` returning the parsed delivered events, and `validSignature(event)`)

```java
package com.payshield.simulator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.*;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class ScenarioFlowTest extends SimulatorTestBase {
    @Test void callbackLostSucceedsWithoutWebhook() {
        create("ps-lost-0001", 50_001);
        await().atMost(Duration.ofSeconds(2)).until(() -> "SUCCEEDED".equals(lookup("lost-0001").get("status")));
        sleepScaled(Duration.ofSeconds(5));
        assertThat(webhooks()).isEmpty();
    }

    @Test void duplicateSendsSameEventThreeTimes() {
        create("ps-dup-0001", 50_002);
        await().atMost(Duration.ofSeconds(3)).until(() -> webhooks().size() == 3);
        assertThat(webhooks()).extracting(e -> e.get("eventId")).containsOnly(webhooks().getFirst().get("eventId"));
    }

    @Test void outOfOrderSendsSucceededThenStalePending() {
        create("ps-ooo-0001", 50_003);
        await().atMost(Duration.ofSeconds(3)).until(() -> webhooks().size() == 2);
        assertThat(webhooks()).extracting(e -> e.get("type")).containsExactly("payment.succeeded", "payment.pending");
        assertThat(Instant.parse((String) webhooks().get(1).get("occurredAt"))).isBefore(Instant.parse((String) webhooks().get(0).get("occurredAt")));
    }

    @Test void timeoutBeforeAcceptStoresNothingFirstTimeThenBehavesOnRetry() {
        var first = create("ps-tba-0001", 50_006);
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(lookupStatus("tba-0001")).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(create("ps-tba-0001", 50_006).getStatusCode()).isEqualTo(HttpStatus.CREATED);   // fault fires once per key
    }

    @Test void timeoutAfterAcceptRespondsSlowlyButRecordsPayment() {
        var start = Instant.now();
        create("ps-taa-0001", 50_005);
        assertThat(Duration.between(start, Instant.now())).isGreaterThanOrEqualTo(Duration.ofMillis(300));   // test timeoutSleep
        assertThat(lookupStatus("taa-0001")).isEqualTo(HttpStatus.OK);
    }

    @Test void reversalFollowsSuccess() {
        create("ps-rev-0001", 50_008);
        await().atMost(Duration.ofSeconds(4)).until(() -> webhooks().size() == 2);
        assertThat(webhooks()).extracting(e -> e.get("type")).containsExactly("payment.succeeded", "payment.reversed");
        assertThat(lookup("rev-0001")).containsEntry("recovery", "REVERSED");
    }

    @Test void refundFollowsSuccess() {
        create("ps-ref-0001", 50_009);
        await().atMost(Duration.ofSeconds(4)).until(() -> webhooks().size() == 2);
        assertThat(webhooks().get(1).get("type")).isEqualTo("refund.completed");
        assertThat(lookup("ref-0001")).containsEntry("recovery", "REFUNDED");
    }

    @Test void amountMismatchReportsWrongAmountEverywhere() {
        create("ps-mis-0001", 50_010);
        await().atMost(Duration.ofSeconds(2)).until(() -> webhooks().size() == 1);
        assertThat(((Map<?, ?>) webhooks().getFirst().get("data")).get("amountPaise")).isEqualTo(50_110);
        assertThat(lookup("mis-0001").get("amountPaise")).isEqualTo(50_110);
    }

    @Test void badSignatureWebhookFailsVerificationButLookupIsTruthful() {
        create("ps-sig-0001", 50_011);
        await().atMost(Duration.ofSeconds(2)).until(() -> webhooks().size() == 1);
        assertThat(validSignature(0)).isFalse();
        assertThat(lookup("sig-0001")).containsEntry("status", "SUCCEEDED");
    }

    @Test void pendingLongSendsPendingThenSucceeded() {
        create("ps-pl-0001", 50_004);
        await().atMost(Duration.ofSeconds(8)).until(() -> webhooks().size() == 2);       // 90 s × 0.05 = 4.5 s
        assertThat(webhooks()).extracting(e -> e.get("type")).containsExactly("payment.pending", "payment.succeeded");
    }

    @Test void finalFailure() {
        create("ps-ff-0001", 50_007);
        await().atMost(Duration.ofSeconds(2)).until(() -> webhooks().size() == 1);
        assertThat(webhooks().getFirst().get("type")).isEqualTo("payment.failed");
    }
}
```

Add to `simulator/src/test/resources/application-test.yml`: `sim.timeout-sleep: 300ms`, `sim.long-pending: 90s`, `sim.recovery-delay: 20s` (the last two are scaled by `delay-scale: 0.05`).

**Step 3: Run** → FAIL.

**Step 4: Implement**

```java
package com.payshield.simulator.scenario;

/** D4 magic amounts. Whole rupees and unknown paise = HEALTHY. ₹x.12 is an APP-side hook, so HEALTHY here. */
public enum Scenario {
    HEALTHY, CALLBACK_LOST, CALLBACK_DUPLICATE, CALLBACK_OUT_OF_ORDER, PENDING_LONG, TIMEOUT_AFTER_ACCEPT,
    TIMEOUT_BEFORE_ACCEPT, FINAL_FAILURE, SUCCESS_THEN_REVERSAL, REFUND_AFTER_SUCCESS, AMOUNT_MISMATCH, BAD_SIGNATURE;

    public static Scenario fromAmount(long amountPaise) {
        int paise = (int) (amountPaise % 100);
        return paise >= 1 && paise <= 11 ? values()[paise] : HEALTHY;
    }
}
```

Extend `SimProperties` with `Duration timeoutSleep` (default 5s, **unscaled**, because it must exceed the app's 3 s read timeout), `Duration longPending` (default 90s, scaled) and `Duration recoveryDelay` (default 20s, scaled).

`PaymentsController.create` changes:

```java
    @PostMapping
    ResponseEntity<PaymentResponse> create(@RequestHeader("Idempotency-Key") String key,
                                           @RequestHeader(name = "X-Sim-Scenario", required = false) String forced,
                                           @Valid @RequestBody CreatePaymentRequest req) {
        var scenario = engine.resolve(key, req.amountPaise(), forced);
        if (scenario == Scenario.TIMEOUT_BEFORE_ACCEPT && engine.firstFaultFor(key)) {
            engine.sleepTimeout();                                         // app times out; nothing recorded
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        }
        String hash = sha256(req.merchantReference() + "|" + req.amountPaise() + "|" + req.currency());
        long recorded = scenario == Scenario.AMOUNT_MISMATCH ? req.amountPaise() + 100 : req.amountPaise();
        var result = store.create(key, req.merchantReference(), recorded, req.currency(), hash, scenario);
        if (result instanceof SimPaymentStore.CreateResult.Created c) {
            engine.onCreated(c.p());
            if (scenario == Scenario.TIMEOUT_AFTER_ACCEPT && engine.firstFaultFor(key)) engine.sleepTimeout();   // accepted, but reply too late
            return ResponseEntity.status(HttpStatus.CREATED).body(PaymentResponse.of(c.p()));
        }
        return result instanceof SimPaymentStore.CreateResult.Replayed r ? ResponseEntity.ok(PaymentResponse.of(r.p())) : ResponseEntity.status(HttpStatus.CONFLICT).build();
    }
```

`ScenarioEngine` additions:

```java
    private final Set<String> faultedKeys = ConcurrentHashMap.newKeySet();
    private final Environment env;   // inject org.springframework.core.env.Environment

    /** X-Sim-Scenario is honoured ONLY under 'chaos' or 'test' profiles. */
    public Scenario resolve(String key, long amountPaise, String forced) {
        if (forced != null && env.matchesProfiles("chaos | test")) return Scenario.valueOf(forced);
        var s = Scenario.fromAmount(amountPaise);
        return (s == Scenario.TIMEOUT_BEFORE_ACCEPT && faultedKeys.contains(key)) ? Scenario.HEALTHY : s;
    }
    public boolean firstFaultFor(String key) { return faultedKeys.add(key); }
    public void sleepTimeout() { try { Thread.sleep(props.timeoutSleep()); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } }

    public void onCreated(SimPayment p) {
        String ref = p.merchantReference();
        Duration d = callbackDelay();
        switch (p.scenario()) {
            case HEALTHY, TIMEOUT_AFTER_ACCEPT, TIMEOUT_BEFORE_ACCEPT, AMOUNT_MISMATCH -> after(d, () -> settleAndNotify(ref, SimPayment.Status.SUCCEEDED, props.webhookSecret()));
            case CALLBACK_LOST -> after(d, () -> store.update(ref, x -> x.withStatus(SimPayment.Status.SUCCEEDED)));
            case CALLBACK_DUPLICATE -> after(d, () -> {
                var evt = event(store.update(ref, x -> x.withStatus(SimPayment.Status.SUCCEEDED)), "payment.succeeded");
                try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
                    for (int i = 0; i < 3; i++) pool.submit(() -> webhooks.send(evt, props.webhookSecret()));
                }
            });
            case CALLBACK_OUT_OF_ORDER -> after(d, () -> {
                var pendingAt = Instant.now().minusSeconds(1);                       // stale event: occurred BEFORE success
                settleAndNotify(ref, SimPayment.Status.SUCCEEDED, props.webhookSecret());
                var stale = store.find(ref).orElseThrow();
                webhooks.send(new WebhookEvent("evt_" + UUID.randomUUID().toString().replace("-", ""), "payment.pending", pendingAt,
                    new WebhookEvent.Data(stale.providerReference(), ref, stale.amountPaise(), stale.currency(), "PENDING", "NONE")), props.webhookSecret());
            });
            case PENDING_LONG -> {
                after(d, () -> webhooks.send(event(store.find(ref).orElseThrow(), "payment.pending"), props.webhookSecret()));
                after(props.scaled(props.longPending()), () -> settleAndNotify(ref, SimPayment.Status.SUCCEEDED, props.webhookSecret()));
            }
            case FINAL_FAILURE -> after(d, () -> settleAndNotify(ref, SimPayment.Status.FAILED, props.webhookSecret()));
            case SUCCESS_THEN_REVERSAL -> {
                after(d, () -> settleAndNotify(ref, SimPayment.Status.SUCCEEDED, props.webhookSecret()));
                after(props.scaled(props.recoveryDelay()), () -> recoverAndNotify(ref, SimPayment.Recovery.REVERSED, "payment.reversed"));
            }
            case REFUND_AFTER_SUCCESS -> {
                after(d, () -> settleAndNotify(ref, SimPayment.Status.SUCCEEDED, props.webhookSecret()));
                after(props.scaled(props.recoveryDelay()), () -> recoverAndNotify(ref, SimPayment.Recovery.REFUNDED, "refund.completed"));
            }
            case BAD_SIGNATURE -> after(d, () -> settleAndNotify(ref, SimPayment.Status.SUCCEEDED, "whsec_wrong_secret_for_bad_signature_case"));
        }
    }

    private void settleAndNotify(String ref, SimPayment.Status status, String secret) {
        var updated = store.update(ref, x -> x.withStatus(status));
        webhooks.send(event(updated, "payment." + status.name().toLowerCase()), secret);
    }
    private void recoverAndNotify(String ref, SimPayment.Recovery recovery, String type) {
        webhooks.send(event(store.update(ref, x -> x.withRecovery(recovery)), type), props.webhookSecret());
    }
```

Delete the old `settle(...)` method from Task 1.9 (it is replaced by `settleAndNotify`).

**Step 5: Run** — `.\mvnw.cmd -pl simulator -am test` → PASS (all simulator tests).

**Step 6: Commit** — `git add simulator && git commit -m "feat(simulator): D4 magic-amount fault scenarios with once-per-key timeouts"`

### Task 2.2: Chaos engine (pure Java) and `chaos` profile wiring

**Files:**
- Create: `simulator/src/main/java/com/payshield/simulator/chaos/{EpisodeType.java,Episode.java,ChaosConfig.java,Conditions.java,ChaosSchedule.java,OutcomeModel.java}`
- Create: `simulator/src/main/java/com/payshield/simulator/chaos/runtime/{ConditionsSource.java,ChaosRuntime.java}` (Spring; kept OUT of the pure `chaos` package)
- Create: `simulator/src/main/java/com/payshield/simulator/auth/AdminTokenFilter.java`, `simulator/src/main/java/com/payshield/simulator/api/AdminController.java`
- Modify: `HealthController.java`, `ScenarioEngine.java` (HEALTHY outcome sampled from conditions under `chaos`)
- Test: `simulator/src/test/java/com/payshield/simulator/chaos/ChaosScheduleTest.java`, `OutcomeModelTest.java`, `PurityTest.java`

**Step 1: Write the failing tests**

```java
package com.payshield.simulator.chaos;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.*;
import org.junit.jupiter.api.Test;

class ChaosScheduleTest {
    static final Instant T0 = Instant.parse("2026-01-05T00:00:00Z");

    @Test void sameSeedSameSchedule() {
        var a = ChaosSchedule.generate(42, T0, Duration.ofDays(2), ChaosConfig.defaults());
        var b = ChaosSchedule.generate(42, T0, Duration.ofDays(2), ChaosConfig.defaults());
        assertThat(a.episodes()).isEqualTo(b.episodes());
        assertThat(ChaosSchedule.generate(43, T0, Duration.ofDays(2), ChaosConfig.defaults()).episodes()).isNotEqualTo(a.episodes());
    }

    @Test void coversEveryTypeAndAllowsOverlap() {
        var s = ChaosSchedule.generate(42, T0, Duration.ofDays(14), ChaosConfig.defaults());
        assertThat(s.episodes()).extracting(Episode::type).contains(EpisodeType.values());
        assertThat(s.episodes()).allSatisfy(e -> assertThat(e.severity()).isBetween(0.2, 1.0));
        boolean overlap = s.episodes().stream().anyMatch(e -> s.at(e.start().plusSeconds(1)).activeEpisodeIds().size() > 1);
        assertThat(overlap).isTrue();
    }

    @Test void conditionsAreHealthyOutsideEpisodesAndDegradedInside() {
        var s = ChaosSchedule.generate(42, T0, Duration.ofDays(14), ChaosConfig.defaults());
        var latency = s.episodes().stream().filter(e -> e.type() == EpisodeType.MERCHANT_LATENCY).findFirst().orElseThrow();
        assertThat(s.at(latency.start().plusSeconds(1)).merchantLatencyFactor()).isGreaterThan(1.0);
        assertThat(s.at(T0.minusSeconds(1))).isEqualTo(Conditions.HEALTHY);
    }
}
```

```java
package com.payshield.simulator.chaos;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.*;
import org.junit.jupiter.api.Test;

/** Labels must not be a deterministic function of conditions (spec §11): both edge cases must exist. */
class OutcomeModelTest {
    final OutcomeModel model = new OutcomeModel(ChaosConfig.defaults());
    static final Duration DEADLINE = Duration.ofSeconds(60);

    boolean delayed(OutcomeModel.Outcome o) { return o.confirmationDelay() == null || o.confirmationDelay().compareTo(DEADLINE) > 0; }

    @Test void healthyConditionsMostlyConfirmButSometimesFail() {
        var rnd = new SplittableRandom(1);
        long delayed = java.util.stream.IntStream.range(0, 20_000).mapToObj(i -> model.sample(Conditions.HEALTHY, rnd)).filter(this::delayed).count();
        assertThat(delayed).isBetween(20L, 400L);          // rare but non-zero: "healthy then unexpected failure"
    }

    @Test void degradedConditionsOftenDelayButSometimesSucceed() {
        var bad = new Conditions(1, 0.3, 6, 0.4, 0.5, 1, 0.01, List.of(1L));
        var rnd = new SplittableRandom(2);
        long delayed = java.util.stream.IntStream.range(0, 5_000).mapToObj(i -> model.sample(bad, rnd)).filter(this::delayed).count();
        assertThat(delayed).isBetween(1_500L, 4_800L);      // elevated, but "degraded yet succeeds" exists
    }
}
```

```java
package com.payshield.simulator.chaos;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.*;
import org.junit.jupiter.api.Test;

/** ml-training reuses this package without Spring on the classpath. */
class PurityTest {
    @Test void chaosPackageHasNoSpringImports() throws Exception {
        try (var files = Files.list(Path.of("src/main/java/com/payshield/simulator/chaos"))) {
            assertThat(files.filter(p -> p.toString().endsWith(".java")))
                .allSatisfy(p -> assertThat(Files.readString(p)).doesNotContain("import org.springframework"));
        }
    }
}
```

**Step 2: Run** → FAIL.

**Step 3: Implement the pure chaos model**

```java
package com.payshield.simulator.chaos;
public enum EpisodeType { MERCHANT_LATENCY, MERCHANT_ERRORS, PROVIDER_LATENCY, PROVIDER_TIMEOUT_BURST, CALLBACK_LOSS, CLIENT_NETWORK }
```

```java
package com.payshield.simulator.chaos;

import java.time.*;

public record Episode(long id, EpisodeType type, Instant start, Duration duration, double severity) {
    public Instant end() { return start.plus(duration); }
    public boolean activeAt(Instant t) { return !t.isBefore(start) && t.isBefore(end()); }
}
```

```java
package com.payshield.simulator.chaos;

import java.time.Duration;

/** meanGapPerType: mean healthy gap between episodes of the same type (exponential). Durations are log-uniform. */
public record ChaosConfig(Duration meanGapPerType, Duration minDuration, Duration maxDuration, double unexpectedFailureRate) {
    public static ChaosConfig defaults() { return new ChaosConfig(Duration.ofHours(3), Duration.ofMinutes(2), Duration.ofMinutes(45), 0.005); }
}
```

```java
package com.payshield.simulator.chaos;

import java.util.List;

public record Conditions(double merchantLatencyFactor, double merchantErrorRate, double providerLatencyFactor, double providerTimeoutRate,
                         double callbackLossRate, double clientRttFactor, double clientErrorRate, List<Long> activeEpisodeIds) {
    public static final Conditions HEALTHY = new Conditions(1, 0.002, 1, 0.002, 0.002, 1, 0.01, List.of());
    public boolean degraded() { return !activeEpisodeIds.isEmpty(); }
}
```

```java
package com.payshield.simulator.chaos;

import java.time.*;
import java.util.*;

public final class ChaosSchedule {
    private final List<Episode> episodes;    // sorted by start
    private final Duration maxDuration;
    private ChaosSchedule(List<Episode> episodes, Duration maxDuration) { this.episodes = List.copyOf(episodes); this.maxDuration = maxDuration; }

    public static ChaosSchedule generate(long seed, Instant start, Duration horizon, ChaosConfig cfg) {
        var rnd = new SplittableRandom(seed);
        var list = new ArrayList<Episode>();
        long id = 0;
        Instant end = start.plus(horizon);
        for (var type : EpisodeType.values()) {
            var typeRnd = rnd.split();
            var t = start;
            while (true) {
                t = t.plusMillis((long) (-Math.log(1 - typeRnd.nextDouble()) * cfg.meanGapPerType().toMillis()));
                if (!t.isBefore(end)) break;
                double lo = Math.log(cfg.minDuration().toMillis()), hi = Math.log(cfg.maxDuration().toMillis());
                long durMs = (long) Math.exp(lo + typeRnd.nextDouble() * (hi - lo));
                list.add(new Episode(id++, type, t, Duration.ofMillis(durMs), 0.2 + 0.8 * typeRnd.nextDouble()));
                t = t.plusMillis(durMs);
            }
        }
        list.sort(Comparator.comparing(Episode::start).thenComparingLong(Episode::id));
        return new ChaosSchedule(list, cfg.maxDuration());
    }

    public static ChaosSchedule of(List<Episode> episodes, Duration maxDuration) {
        var sorted = new ArrayList<>(episodes); sorted.sort(Comparator.comparing(Episode::start));
        return new ChaosSchedule(sorted, maxDuration);
    }

    public List<Episode> episodes() { return episodes; }

    public Conditions at(Instant t) {
        double mLat = 1, mErr = 0.002, pLat = 1, pTo = 0.002, cb = 0.002, cRtt = 1, cErr = 0.01;
        var active = new ArrayList<Long>();
        Instant earliest = t.minus(maxDuration);
        for (var e : episodes) {
            if (e.start().isAfter(t)) break;
            if (e.start().isBefore(earliest) || !e.activeAt(t)) continue;
            active.add(e.id());
            double s = e.severity();
            switch (e.type()) {
                case MERCHANT_LATENCY -> mLat *= 1 + 9 * s;
                case MERCHANT_ERRORS -> mErr = Math.max(mErr, 0.6 * s);
                case PROVIDER_LATENCY -> pLat *= 1 + 9 * s;
                case PROVIDER_TIMEOUT_BURST -> pTo = Math.max(pTo, 0.5 * s);
                case CALLBACK_LOSS -> cb = Math.max(cb, 0.7 * s);
                case CLIENT_NETWORK -> { cRtt *= 1 + 14 * s; cErr = Math.max(cErr, 0.4 * s); }
            }
        }
        return active.isEmpty() ? Conditions.HEALTHY : new Conditions(mLat, mErr, pLat, pTo, cb, cRtt, cErr, List.copyOf(active));
    }
}
```

```java
package com.payshield.simulator.chaos;

import java.time.Duration;
import java.util.SplittableRandom;

/**
 * Samples when the merchant would hold VERIFIED confirmation for a payment initiated under `c`.
 * Deliberately stochastic: degraded-but-succeeds and healthy-but-fails both occur.
 */
public final class OutcomeModel {
    public record Outcome(Duration confirmationDelay, boolean callbackLost, boolean providerTimedOut) {}   // delay null = never confirmed
    private final ChaosConfig cfg;
    public OutcomeModel(ChaosConfig cfg) { this.cfg = cfg; }

    public Outcome sample(Conditions c, SplittableRandom rnd) {
        if (rnd.nextDouble() < cfg.unexpectedFailureRate()) return new Outcome(null, false, false);
        double seconds = Math.exp(Math.log(2.0) + 0.5 * rnd.nextGaussian()) * c.providerLatencyFactor();   // median 2 s
        boolean timedOut = rnd.nextDouble() < c.providerTimeoutRate();
        if (timedOut) seconds += 30 + rnd.nextDouble() * 90;
        boolean lost = rnd.nextDouble() < c.callbackLossRate() || rnd.nextDouble() < c.merchantErrorRate() * 0.5;
        if (lost) seconds = Math.max(seconds, 60 + rnd.nextDouble() * 60);   // only reconciliation polling finds it
        return new Outcome(Duration.ofMillis((long) (seconds * 1000)), lost, timedOut);
    }
}
```

**Step 4: Wire the `chaos` profile (Spring side)**

```java
package com.payshield.simulator.chaos.runtime;

import com.payshield.simulator.chaos.Conditions;
import java.time.Instant;

public interface ConditionsSource { Conditions at(Instant t); }
```

```java
package com.payshield.simulator.chaos.runtime;

import com.payshield.simulator.chaos.*;
import com.payshield.simulator.config.SimProperties;
import java.time.*;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import org.springframework.context.annotation.*;

@Configuration
class ChaosRuntime {
    @Bean @Profile("!chaos")
    ConditionsSource healthy() { return t -> Conditions.HEALTHY; }

    @Bean @Profile("chaos")
    Injectable chaos(SimProperties props) { return new Injectable(ChaosSchedule.generate(props.seed(), Instant.now(), Duration.ofDays(1), ChaosConfig.defaults())); }

    /** Seeded schedule + episodes injected live through /sim/admin (demos). */
    public static final class Injectable implements ConditionsSource {
        private final ChaosSchedule seeded; private final List<Episode> injected = new CopyOnWriteArrayList<>();
        Injectable(ChaosSchedule seeded) { this.seeded = seeded; }
        public Episode inject(EpisodeType type, Duration duration, double severity) {
            var e = new Episode(-1 - injected.size(), type, Instant.now(), duration, severity); injected.add(e); return e;
        }
        public void clearInjected() { injected.clear(); }
        public List<Episode> episodes() { var all = new ArrayList<>(seeded.episodes()); all.addAll(injected); return all; }
        @Override public Conditions at(Instant t) {
            var all = new ArrayList<>(seeded.episodes()); all.addAll(injected);
            return ChaosSchedule.of(all, Duration.ofDays(1)).at(t);
        }
    }
}
```

`HealthController` now injects `ConditionsSource` and degrades its responses:

```java
    @GetMapping("/health")
    ResponseEntity<Map<String, String>> providerHealth() {
        var c = conditions.at(Instant.now());
        sleep(Math.min(5_000, Math.round(250 * c.providerLatencyFactor() * jitter())));
        return random() < c.providerTimeoutRate() ? ResponseEntity.status(503).build() : ResponseEntity.ok(Map.of("status", "UP"));
    }

    @GetMapping("/merchant/ping")
    ResponseEntity<Map<String, String>> merchantPing() {
        var c = conditions.at(Instant.now());
        sleep(Math.min(5_000, Math.round(120 * c.merchantLatencyFactor() * jitter())));
        return random() < c.merchantErrorRate() ? ResponseEntity.status(503).build() : ResponseEntity.ok(Map.of("status", "UP"));
    }
    // jitter() = exp(0.25 * gaussian); random()/gaussian from a synchronized SplittableRandom(seed)
```

`ScenarioEngine.onCreated`, HEALTHY branch under `chaos`: sample `new OutcomeModel(ChaosConfig.defaults()).sample(conditions.at(now), rnd)`. If `confirmationDelay == null`, keep the payment PENDING and never send. Otherwise settle after `scaled(delay)`, and send the webhook only when `!callbackLost`.

`AdminTokenFilter` (same shape as `ApiKeyFilter`, header `X-Sim-Admin-Token`, path `/sim/admin/`). `AdminController` and the filter are annotated `@Profile("chaos")`, so outside `chaos` the routes do not exist (404).

```java
@RestController @Profile("chaos") @RequestMapping("/sim/admin")
class AdminController {
    record InjectRequest(EpisodeType type, Duration duration, double severity) {}
    private final ChaosRuntime.Injectable chaos;
    AdminController(ChaosRuntime.Injectable chaos) { this.chaos = chaos; }
    @GetMapping("/episodes") List<Episode> episodes() { return chaos.episodes(); }
    @PostMapping("/episodes") Episode inject(@RequestBody InjectRequest r) {
        return chaos.inject(r.type(), r.duration(), Math.clamp(r.severity(), 0.0, 1.0));
    }
    @DeleteMapping("/episodes") void clear() { chaos.clearInjected(); }
}
```

Add `AdminRoutesTest`: without `chaos`, `GET /sim/admin/episodes` → 404; with `@ActiveProfiles({"test","chaos"})`, no token → 401, valid token → 200.

**Step 5: Run** → PASS. **Step 6: Commit** — `git add simulator && git commit -m "feat(simulator): seeded chaos schedule, stochastic outcome model, chaos-only admin API"`

### Task 2.3: `risk-model` — features, encoding, standardisation, rule baseline

**Files:**
- Create: `risk-model/src/main/java/com/payshield/riskmodel/{PaymentFeatures.java,FeatureEncoder.java,Standardizer.java,ReasonCode.java,RiskPrediction.java,RiskPredictor.java,RuleBasedRiskPredictor.java}`
- Test: `risk-model/src/test/java/com/payshield/riskmodel/{FeatureEncoderTest.java,StandardizerTest.java,RuleBasedRiskPredictorTest.java}`

**Step 1: Write the failing tests**

```java
package com.payshield.riskmodel;

import static org.assertj.core.api.Assertions.*;

import org.junit.jupiter.api.Test;

class FeatureEncoderTest {
    static final FeatureEncoder.Imputation IMP = new FeatureEncoder.Imputation(300, 0.01, 0.02);
    static PaymentFeatures healthy() { return new PaymentFeatures(80, 0, 120, 0.0, 250.0, 0.0, 0.0, 2_000, 50_000, 13); }

    @Test void orderIsFrozenAndLabelFree() {
        assertThat(FeatureEncoder.FEATURE_ORDER).hasSize(12).doesNotContain("confirmation_delayed").doesNotHaveDuplicates();
    }

    @Test void encodesInOrder() {
        double[] v = FeatureEncoder.encode(healthy(), IMP);
        assertThat(v).hasSize(12);
        assertThat(v[0]).isCloseTo(Math.log1p(80), within(1e-9));
        assertThat(v[7]).isZero();                                  // provider_metrics_missing
        assertThat(v[8]).isCloseTo(2.0, within(1e-9));             // telemetry_age_s
        assertThat(v[10]).isCloseTo(Math.sin(2 * Math.PI * 13 / 24), within(1e-9));
    }

    @Test void missingProviderMetricsAreImputedAndFlaggedNeverZeroRisk() {
        var f = new PaymentFeatures(80, 0, 120, 0.0, null, null, null, 2_000, 50_000, 13);
        double[] v = FeatureEncoder.encode(f, IMP);
        assertThat(f.providerMetricsMissing()).isTrue();
        assertThat(v[4]).isCloseTo(Math.log1p(300), within(1e-9));
        assertThat(v[5]).isEqualTo(0.01);
        assertThat(v[7]).isEqualTo(1.0);
    }
}
```

```java
package com.payshield.riskmodel;

import static org.assertj.core.api.Assertions.*;

import java.util.List;
import org.junit.jupiter.api.Test;

class StandardizerTest {
    @Test void fitsZeroMeanUnitVarianceAndGuardsConstantColumns() {
        var s = Standardizer.fit(List.of(new double[]{1, 5}, new double[]{3, 5}));
        assertThat(s.apply(new double[]{2, 5})).containsExactly(0.0, 0.0);
        assertThat(s.apply(new double[]{3, 5})[0]).isCloseTo(1.0, within(1e-9));
        assertThat(s.stds()[1]).isEqualTo(1.0);
    }
}
```

```java
package com.payshield.riskmodel;

import static com.payshield.riskmodel.ReasonCode.*;
import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class RuleBasedRiskPredictorTest {
    final RuleBasedRiskPredictor rules = new RuleBasedRiskPredictor();

    @Test void healthyIsLowWithNoReasons() {
        var p = rules.predict(new PaymentFeatures(80, 0, 120, 0.0, 250.0, 0.0, 0.0, 2_000, 50_000, 13));
        assertThat(p.riskIndex()).isLessThan(30);
        assertThat(p.reasons()).isEmpty();
        assertThat(p.modelVersion()).isEqualTo("rules-v1");
    }

    @Test void degradedMerchantAndTimeoutsAreHighWithReasons() {
        var p = rules.predict(new PaymentFeatures(80, 0, 2_500, 0.0, 250.0, 0.12, 0.0, 2_000, 50_000, 13));
        assertThat(p.riskIndex()).isGreaterThanOrEqualTo(60);
        assertThat(p.reasons()).containsExactly(MERCHANT_RESPONSE_DEGRADED, RECENT_PROVIDER_TIMEOUTS);
    }

    @Test void missingProviderMetricsAddsReasonButNoInventedScore() {
        var p = rules.predict(new PaymentFeatures(80, 0, 120, 0.0, null, null, null, 2_000, 50_000, 13));
        assertThat(p.reasons()).contains(PROVIDER_METRICS_MISSING);
    }

    @Test void indexIsCappedAt100() {
        var p = rules.predict(new PaymentFeatures(5_000, 0.9, 9_000, 0.9, 9_000.0, 0.9, 0.9, 2_000, 50_000, 13));
        assertThat(p.riskIndex()).isEqualTo(100);
    }
}
```

**Step 2: Run** — `.\mvnw.cmd -pl risk-model test` → FAIL.

**Step 3: Implement**

```java
package com.payshield.riskmodel;

/** Pre-payment features (spec §11). Provider metrics are nullable: "unavailable" must never read as "healthy". */
public record PaymentFeatures(double clientRttP95Ms, double clientRequestErrorRate, double merchantLatencyP95Ms, double merchantErrorRate5m,
                              Double providerLatencyP95Ms, Double providerTimeoutRate5m, Double providerConfirmationDelayRate15m,
                              long telemetryAgeMs, long amountPaise, int hourOfDay) {
    public boolean providerMetricsMissing() {
        return providerLatencyP95Ms == null || providerTimeoutRate5m == null || providerConfirmationDelayRate15m == null;
    }
}
```

```java
package com.payshield.riskmodel;

import java.util.List;

public final class FeatureEncoder {
    /** FROZEN. Changing order or meaning requires a new model version; TribuoRiskPredictor refuses mismatches. */
    public static final List<String> FEATURE_ORDER = List.of(
        "client_rtt_p95_log", "client_request_error_rate", "merchant_latency_p95_log", "merchant_error_rate_5m",
        "provider_latency_p95_log", "provider_timeout_rate_5m", "provider_confirmation_delay_rate_15m", "provider_metrics_missing",
        "telemetry_age_s", "amount_log", "hour_sin", "hour_cos");

    /** Training-set medians used when provider metrics are unavailable (paired with the missing flag). */
    public record Imputation(double providerLatencyP95Ms, double providerTimeoutRate5m, double providerConfirmationDelayRate15m) {}

    private FeatureEncoder() {}

    public static double[] encode(PaymentFeatures f, Imputation imp) {
        double angle = 2 * Math.PI * f.hourOfDay() / 24.0;
        return new double[]{
            Math.log1p(f.clientRttP95Ms()), f.clientRequestErrorRate(),
            Math.log1p(f.merchantLatencyP95Ms()), f.merchantErrorRate5m(),
            Math.log1p(orElse(f.providerLatencyP95Ms(), imp.providerLatencyP95Ms())),
            orElse(f.providerTimeoutRate5m(), imp.providerTimeoutRate5m()),
            orElse(f.providerConfirmationDelayRate15m(), imp.providerConfirmationDelayRate15m()),
            f.providerMetricsMissing() ? 1.0 : 0.0,
            f.telemetryAgeMs() / 1000.0, Math.log1p(f.amountPaise() / 100.0), Math.sin(angle), Math.cos(angle)};
    }
    private static double orElse(Double v, double fallback) { return v == null ? fallback : v; }
}
```

```java
package com.payshield.riskmodel;

import java.util.List;

public record Standardizer(double[] means, double[] stds) {
    public static Standardizer fit(List<double[]> rows) {
        int n = rows.size(), d = rows.getFirst().length;
        double[] mean = new double[d], std = new double[d];
        for (double[] r : rows) for (int j = 0; j < d; j++) mean[j] += r[j] / n;
        for (double[] r : rows) for (int j = 0; j < d; j++) std[j] += Math.pow(r[j] - mean[j], 2) / n;
        for (int j = 0; j < d; j++) std[j] = std[j] < 1e-12 ? 1.0 : Math.sqrt(std[j]);
        return new Standardizer(mean, std);
    }
    public double[] apply(double[] x) {
        double[] z = new double[x.length];
        for (int j = 0; j < x.length; j++) z[j] = (x[j] - means[j]) / stds[j];
        return z;
    }
}
```

```java
package com.payshield.riskmodel;

/** Plain-language reasons shown to customers. Labels are the ONLY customer copy for reasons. */
public enum ReasonCode {
    MERCHANT_RESPONSE_DEGRADED("Merchant service is responding slowly"),
    MERCHANT_ERRORS_ELEVATED("Merchant service errors are elevated"),
    RECENT_PROVIDER_TIMEOUTS("Recent payment-provider timeouts"),
    PROVIDER_RESPONSE_SLOW("Payment provider is responding slowly"),
    CONFIRMATION_DELAYS_ELEVATED("Recent confirmations are taking longer than usual"),
    CLIENT_CONNECTION_UNSTABLE("Your connection looks unstable"),
    PROVIDER_METRICS_MISSING("Payment-provider health is unavailable, so we can't vouch for it"),
    TELEMETRY_STALE("Health data is out of date"),
    TELEMETRY_MISSING("Not enough health data yet"),
    MERCHANT_OUTAGE("Merchant service is currently unavailable"),
    PROVIDER_UNREACHABLE("Payment provider is unreachable");

    public final String label;
    ReasonCode(String label) { this.label = label; }
}
```

```java
package com.payshield.riskmodel;

import java.util.List;

/** riskIndex 0..100. `probability` is calibrated only for model versions whose manifest says so; else NaN. */
public record RiskPrediction(int riskIndex, double probability, List<ReasonCode> reasons, String modelVersion) {}
```

```java
package com.payshield.riskmodel;

public interface RiskPredictor {
    RiskPrediction predict(PaymentFeatures features);
    String version();
}
```

```java
package com.payshield.riskmodel;

import static com.payshield.riskmodel.ReasonCode.*;

import java.util.*;

/** Transparent baseline (spec §11 step 1) and fallback. Thresholds are the same ones the UI uses for signal labels. */
public final class RuleBasedRiskPredictor implements RiskPredictor {
    public static final String VERSION = "rules-v1";
    public static final double MERCHANT_SLOW_MS = 800, MERCHANT_VERY_SLOW_MS = 2_000, MERCHANT_ERROR_RATE = 0.05;
    public static final double PROVIDER_SLOW_MS = 1_500, PROVIDER_TIMEOUT_RATE = 0.05, CONFIRMATION_DELAY_RATE = 0.10;
    public static final double CLIENT_SLOW_MS = 1_500, CLIENT_ERROR_RATE = 0.20;

    @Override public String version() { return VERSION; }

    @Override
    public RiskPrediction predict(PaymentFeatures f) {
        int score = 5;
        var reasons = new ArrayList<ReasonCode>();
        if (f.merchantLatencyP95Ms() > MERCHANT_SLOW_MS) { score += f.merchantLatencyP95Ms() > MERCHANT_VERY_SLOW_MS ? 45 : 30; reasons.add(MERCHANT_RESPONSE_DEGRADED); }
        if (f.merchantErrorRate5m() >= MERCHANT_ERROR_RATE) { score += 25; reasons.add(MERCHANT_ERRORS_ELEVATED); }
        if (f.providerTimeoutRate5m() != null && f.providerTimeoutRate5m() >= PROVIDER_TIMEOUT_RATE) { score += 35; reasons.add(RECENT_PROVIDER_TIMEOUTS); }
        if (f.providerLatencyP95Ms() != null && f.providerLatencyP95Ms() > PROVIDER_SLOW_MS) { score += 20; reasons.add(PROVIDER_RESPONSE_SLOW); }
        if (f.providerConfirmationDelayRate15m() != null && f.providerConfirmationDelayRate15m() >= CONFIRMATION_DELAY_RATE) { score += 30; reasons.add(CONFIRMATION_DELAYS_ELEVATED); }
        if (f.clientRttP95Ms() > CLIENT_SLOW_MS || f.clientRequestErrorRate() >= CLIENT_ERROR_RATE) { score += 20; reasons.add(CLIENT_CONNECTION_UNSTABLE); }
        if (f.providerMetricsMissing()) reasons.add(PROVIDER_METRICS_MISSING);
        return new RiskPrediction(Math.min(100, score), Double.NaN, List.copyOf(reasons), VERSION);
    }
}
```

**Step 4: Run** → PASS. **Step 5: Commit** — `git add risk-model && git commit -m "feat(risk-model): frozen feature schema, standardizer and rule-based baseline"`

### Task 2.4: `ml-training` — leakage-safe synthetic dataset generator and splitter

**Files:**
- Create: `ml-training/src/main/java/com/payshield/mltraining/dataset/{Example.java,TelemetryObserver.java,DatasetGenerator.java,Splitter.java,Splits.java,CsvWriter.java}`
- Test: `ml-training/src/test/java/com/payshield/mltraining/dataset/{DatasetGeneratorTest.java,SplitterTest.java,TelemetryObserverTest.java}`

**Design (read before coding):**
- Virtual time over a 14-day horizon (`seed=42`). Probes fire every 5 s. Payments arrive as a Poisson process with a mean gap of 20 s (about 60k payments).
- **Features at time `t` use only information observable at `t`:**
  - probe samples in `[t−5m, t]`
  - provider timeout rate from payments initiated in `[t−5m, t−3s]` (the initiation outcome is known 3 s after initiating)
  - confirmation-delay rate from payments initiated in `[t−15m−60s, t−60s]` (their 60 s deadline has passed)
- **Label** = `OutcomeModel` delay is null or > 60 s. It is drawn from the simulator's outcome model, never from the rule predictor.
- With probability 5 % per payment, or when fewer than 5 observations exist, provider metrics are hidden. This simulates feed outages.
- **Splits** are time-ordered: train days 1–9, validation days 10–11, test days 12–14, with a 1 h purge gap at each boundary. Any example whose active episode **started in a different segment** is dropped, so one incident never spans two splits.

**Step 1: Write the failing tests**

```java
package com.payshield.mltraining.dataset;

import static org.assertj.core.api.Assertions.*;

import java.time.Duration;
import java.util.*;
import org.junit.jupiter.api.*;

class DatasetGeneratorTest {
    static List<Example> data;
    @BeforeAll static void generate() { data = new DatasetGenerator().generate(DatasetGenerator.Config.defaults(42).withHorizon(Duration.ofDays(3))); }

    @Test void deterministicForSeed() {
        var again = new DatasetGenerator().generate(DatasetGenerator.Config.defaults(42).withHorizon(Duration.ofDays(3)));
        assertThat(again).isEqualTo(data);
    }

    @Test void timeOrderedAndReasonablePrevalence() {
        assertThat(data).isSortedAccordingTo(Comparator.comparing(Example::initiatedAt));
        double prevalence = data.stream().filter(Example::delayed).count() / (double) data.size();
        assertThat(prevalence).isBetween(0.03, 0.35);
    }

    @Test void containsBothEdgeCasesFromSpec() {
        assertThat(data).anyMatch(e -> !e.degraded() && e.delayed());      // healthy conditions, unexpected failure
        assertThat(data).anyMatch(e -> e.degraded() && !e.delayed());      // unstable conditions, payment still fine
    }

    @Test void providerMetricsSometimesMissing() {
        assertThat(data).anyMatch(e -> e.features().providerMetricsMissing());
        assertThat(data).anyMatch(e -> !e.features().providerMetricsMissing());
    }
}
```

```java
package com.payshield.mltraining.dataset;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.*;
import org.junit.jupiter.api.Test;

/** Leakage guard: a payment whose deadline has not passed must not influence the delay-rate feature. */
class TelemetryObserverTest {
    @Test void confirmationDelayRateIgnoresPaymentsStillWithinDeadline() {
        var obs = new TelemetryObserver(Duration.ofSeconds(60));
        var t0 = Instant.parse("2026-01-05T10:00:00Z");
        for (int i = 0; i < 10; i++) obs.recordPayment(t0.plusSeconds(i), false, true);   // all delayed
        assertThat(obs.confirmationDelayRate15m(t0.plusSeconds(30))).isEmpty();              // deadlines not reached yet
        assertThat(obs.confirmationDelayRate15m(t0.plusSeconds(75)).orElseThrow()).isEqualTo(1.0);
    }
}
```

```java
package com.payshield.mltraining.dataset;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.*;
import java.util.stream.*;
import org.junit.jupiter.api.Test;

class SplitterTest {
    @Test void timeOrderedPurgedAndEpisodeDisjoint() {
        var cfg = DatasetGenerator.Config.defaults(42);
        var data = new DatasetGenerator().generate(cfg);
        var s = Splitter.split(data, cfg.start(), Duration.ofDays(9), Duration.ofDays(2), Duration.ofHours(1));
        assertThat(s.train().getLast().initiatedAt()).isBefore(s.validation().getFirst().initiatedAt());
        assertThat(s.validation().getLast().initiatedAt()).isBefore(s.test().getFirst().initiatedAt());
        Set<Long> tr = episodes(s.train()), va = episodes(s.validation()), te = episodes(s.test());
        assertThat(tr).doesNotContainAnyElementsOf(va).doesNotContainAnyElementsOf(te);
        assertThat(va).doesNotContainAnyElementsOf(te);
        assertThat(s.train()).hasSizeGreaterThan(s.validation().size());
    }
    static Set<Long> episodes(List<Example> xs) { return xs.stream().flatMap(e -> e.activeEpisodes().stream()).collect(Collectors.toSet()); }
}
```

**Step 2: Run** — `.\mvnw.cmd -pl ml-training -am test` → FAIL.

**Step 3: Implement**

```java
package com.payshield.mltraining.dataset;

import com.payshield.riskmodel.PaymentFeatures;
import java.time.Instant;
import java.util.List;

/** One payment at initiation time. `delayed` is the LABEL and is never fed to the encoder. */
public record Example(Instant initiatedAt, PaymentFeatures features, boolean delayed, List<Long> activeEpisodes, boolean degraded) {}
```

```java
package com.payshield.mltraining.dataset;

import java.time.*;
import java.util.*;

/** Rolling, strictly-causal telemetry windows in virtual time. */
public final class TelemetryObserver {
    private record Probe(Instant at, double latencyMs, boolean ok) {}
    private record Paid(Instant at, boolean timedOut, boolean delayed) {}
    private final Deque<Probe> merchant = new ArrayDeque<>(), provider = new ArrayDeque<>();
    private final Deque<Paid> payments = new ArrayDeque<>();
    private final Duration deadline;
    private Instant lastProbe = Instant.EPOCH;

    public TelemetryObserver(Duration deadline) { this.deadline = deadline; }

    public void recordMerchant(Instant at, double ms, boolean ok) { merchant.addLast(new Probe(at, ms, ok)); lastProbe = at; trim(merchant, at, Duration.ofMinutes(5)); }
    public void recordProvider(Instant at, double ms, boolean ok) { provider.addLast(new Probe(at, ms, ok)); trim(provider, at, Duration.ofMinutes(5)); }
    public void recordPayment(Instant at, boolean timedOut, boolean delayed) {
        payments.addLast(new Paid(at, timedOut, delayed));
        while (!payments.isEmpty() && payments.peekFirst().at().isBefore(at.minus(Duration.ofMinutes(15)).minus(deadline).minusSeconds(5))) payments.removeFirst();
    }

    public double merchantP95(Instant t) { return p95(merchant); }
    public double merchantErrorRate(Instant t) { return merchant.isEmpty() ? 0 : merchant.stream().filter(p -> !p.ok()).count() / (double) merchant.size(); }
    public OptionalDouble providerP95(Instant t) { return provider.size() < 5 ? OptionalDouble.empty() : OptionalDouble.of(p95(provider)); }
    public long telemetryAgeMs(Instant t) { return Duration.between(lastProbe, t).toMillis(); }

    public OptionalDouble providerTimeoutRate5m(Instant t) {
        var window = payments.stream().filter(p -> !p.at().isBefore(t.minus(Duration.ofMinutes(5))) && !p.at().isAfter(t.minusSeconds(3))).toList();
        return window.size() < 5 ? OptionalDouble.empty() : OptionalDouble.of(window.stream().filter(Paid::timedOut).count() / (double) window.size());
    }

    public OptionalDouble confirmationDelayRate15m(Instant t) {
        Instant to = t.minus(deadline), from = to.minus(Duration.ofMinutes(15));
        var window = payments.stream().filter(p -> !p.at().isBefore(from) && !p.at().isAfter(to)).toList();
        return window.size() < 5 ? OptionalDouble.empty() : OptionalDouble.of(window.stream().filter(Paid::delayed).count() / (double) window.size());
    }

    private static void trim(Deque<Probe> q, Instant now, Duration window) { while (!q.isEmpty() && q.peekFirst().at().isBefore(now.minus(window))) q.removeFirst(); }
    private static double p95(Deque<Probe> q) {
        if (q.isEmpty()) return 0;
        double[] xs = q.stream().mapToDouble(Probe::latencyMs).sorted().toArray();
        return xs[(int) Math.min(xs.length - 1, Math.ceil(0.95 * xs.length) - 1)];
    }
}
```

> The `TelemetryObserverTest` passes a window of 10 payments, so the `< 5` minimum is met. The 15-minute trim keeps payments long enough for the delay-rate window.

```java
package com.payshield.mltraining.dataset;

import com.payshield.riskmodel.PaymentFeatures;
import com.payshield.simulator.chaos.*;
import java.time.*;
import java.util.*;

public final class DatasetGenerator {
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final long[] AMOUNTS_PAISE = {10_000, 20_000, 50_000, 100_000, 200_000};
    private static final Duration DEADLINE = Duration.ofSeconds(60);

    public record Config(long seed, Instant start, Duration horizon, Duration meanInterArrival, Duration probeInterval,
                         double providerFeedMissingRate, ChaosConfig chaos) {
        public static Config defaults(long seed) {
            return new Config(seed, Instant.parse("2026-01-05T00:00:00Z"), Duration.ofDays(14), Duration.ofSeconds(20), Duration.ofSeconds(5), 0.05, ChaosConfig.defaults());
        }
        public Config withHorizon(Duration h) { return new Config(seed, start, h, meanInterArrival, probeInterval, providerFeedMissingRate, chaos); }
    }

    public List<Example> generate(Config cfg) {
        var root = new SplittableRandom(cfg.seed());
        var schedule = ChaosSchedule.generate(root.nextLong(), cfg.start(), cfg.horizon(), cfg.chaos());
        var outcomes = new OutcomeModel(cfg.chaos());
        SplittableRandom probeRnd = root.split(), arrivalRnd = root.split(), outcomeRnd = root.split(), clientRnd = root.split();
        var obs = new TelemetryObserver(DEADLINE);
        var out = new ArrayList<Example>();
        Instant end = cfg.start().plus(cfg.horizon()), nextProbe = cfg.start();
        Instant t = cfg.start().plus(cfg.probeInterval().multipliedBy(60));        // 5 min warm-up of probes

        while (true) {
            t = t.plusMillis((long) (-Math.log(1 - arrivalRnd.nextDouble()) * cfg.meanInterArrival().toMillis()));
            if (!t.isBefore(end)) break;
            for (; !nextProbe.isAfter(t); nextProbe = nextProbe.plus(cfg.probeInterval())) {
                var c = schedule.at(nextProbe);
                obs.recordMerchant(nextProbe, 120 * c.merchantLatencyFactor() * jitter(probeRnd), probeRnd.nextDouble() >= c.merchantErrorRate());
                obs.recordProvider(nextProbe, 250 * c.providerLatencyFactor() * jitter(probeRnd), probeRnd.nextDouble() >= c.providerTimeoutRate());
            }
            var c = schedule.at(t);
            double[] pings = {ping(c, clientRnd), ping(c, clientRnd), ping(c, clientRnd)};
            long failures = Arrays.stream(pings).filter(Double::isNaN).count();
            double clientP95 = Arrays.stream(pings).filter(d -> !Double.isNaN(d)).max().orElse(5_000);
            boolean hideProvider = clientRnd.nextDouble() < cfg.providerFeedMissingRate();
            var pLat = obs.providerP95(t); var pTo = obs.providerTimeoutRate5m(t); var pDel = obs.confirmationDelayRate15m(t);
            boolean missing = hideProvider || pLat.isEmpty() || pTo.isEmpty() || pDel.isEmpty();
            var features = new PaymentFeatures(clientP95, failures / 3.0, obs.merchantP95(t), obs.merchantErrorRate(t),
                missing ? null : pLat.getAsDouble(), missing ? null : pTo.getAsDouble(), missing ? null : pDel.getAsDouble(),
                obs.telemetryAgeMs(t), AMOUNTS_PAISE[clientRnd.nextInt(AMOUNTS_PAISE.length)], t.atZone(IST).getHour());

            var o = outcomes.sample(c, outcomeRnd);
            boolean delayed = o.confirmationDelay() == null || o.confirmationDelay().compareTo(DEADLINE) > 0;
            out.add(new Example(t, features, delayed, c.activeEpisodeIds(), c.degraded()));
            obs.recordPayment(t, o.providerTimedOut(), delayed);      // becomes observable to LATER payments only
        }
        return out;
    }

    private static double jitter(SplittableRandom r) { return Math.exp(0.25 * r.nextGaussian()); }
    /** Returns NaN for a failed ping. */
    private static double ping(Conditions c, SplittableRandom r) { return r.nextDouble() < c.clientErrorRate() ? Double.NaN : 80 * c.clientRttFactor() * jitter(r); }
}
```

```java
package com.payshield.mltraining.dataset;

import java.util.List;
public record Splits(List<Example> train, List<Example> validation, List<Example> test) {}
```

```java
package com.payshield.mltraining.dataset;

import java.time.*;
import java.util.*;

public final class Splitter {
    private Splitter() {}

    public static Splits split(List<Example> data, Instant start, Duration train, Duration validation, Duration purge) {
        Instant valStart = start.plus(train), testStart = valStart.plus(validation);
        Map<Long, Integer> episodeSegment = new HashMap<>();
        for (var e : data) for (long id : e.activeEpisodes()) episodeSegment.putIfAbsent(id, segment(e.initiatedAt(), valStart, testStart));
        List<Example> tr = new ArrayList<>(), va = new ArrayList<>(), te = new ArrayList<>();
        for (var e : data) {
            Instant t = e.initiatedAt();
            if (near(t, valStart, purge) || near(t, testStart, purge)) continue;
            int seg = segment(t, valStart, testStart);
            if (e.activeEpisodes().stream().anyMatch(id -> episodeSegment.get(id) != seg)) continue;   // incident spans segments
            (seg == 0 ? tr : seg == 1 ? va : te).add(e);
        }
        return new Splits(List.copyOf(tr), List.copyOf(va), List.copyOf(te));
    }
    private static int segment(Instant t, Instant valStart, Instant testStart) { return t.isBefore(valStart) ? 0 : t.isBefore(testStart) ? 1 : 2; }
    private static boolean near(Instant t, Instant boundary, Duration gap) { return Duration.between(t, boundary).abs().compareTo(gap) < 0; }
}
```

> `episodeSegment` assigns each episode to the segment of the **first** example observed during it. Because examples are time-ordered, that is the segment containing the episode's start (or the earliest observed part of it). The `SplitterTest` asserts disjointness.

`CsvWriter.write(Path, List<Example>)` writes one header row (`initiated_at`, then the feature names, then `delayed`) and the raw feature values, for inspection under `ml-training/out/` (gitignored).

**Step 4: Run** → PASS. **Step 5: Commit** — `git add ml-training && git commit -m "feat(ml): causal synthetic dataset from simulator chaos model with episode-grouped time splits"`

### Task 2.5: Training, Platt calibration, metrics, versioned artifact

**Files:**
- Create: `risk-model/src/main/java/com/payshield/riskmodel/calibration/PlattCalibrator.java`
- Create: `risk-model/src/main/java/com/payshield/riskmodel/artifact/{ModelManifest.java,ModelArtifacts.java,ModelLoadException.java}`
- Create: `ml-training/src/main/java/com/payshield/mltraining/train/{Trainer.java,Metrics.java}`
- Modify: `ml-training/src/main/java/com/payshield/mltraining/Cli.java`
- Test: `risk-model/src/test/java/com/payshield/riskmodel/calibration/PlattCalibratorTest.java`, `ml-training/src/test/java/com/payshield/mltraining/train/{MetricsTest.java,TrainerTest.java}`

**Step 1: Write the failing tests**

```java
package com.payshield.riskmodel.calibration;

import static org.assertj.core.api.Assertions.*;

import java.util.SplittableRandom;
import org.junit.jupiter.api.Test;

class PlattCalibratorTest {
    @Test void correctsOverconfidentScores() {
        var rnd = new SplittableRandom(7);
        int n = 20_000; double[] raw = new double[n]; boolean[] y = new boolean[n];
        for (int i = 0; i < n; i++) {
            double trueP = rnd.nextDouble();
            y[i] = rnd.nextDouble() < trueP;
            raw[i] = Math.pow(trueP, 0.3);                     // systematically over-confident
        }
        var cal = PlattCalibrator.fit(raw, y);
        assertThat(cal.apply(Math.pow(0.2, 0.3))).isCloseTo(0.2, within(0.07));
        assertThat(cal.apply(Math.pow(0.8, 0.3))).isCloseTo(0.8, within(0.07));
    }

    @Test void monotonic() {
        var cal = new PlattCalibrator(1.3, -0.4);
        assertThat(cal.apply(0.2)).isLessThan(cal.apply(0.6));
    }
}
```

```java
package com.payshield.mltraining.train;

import static org.assertj.core.api.Assertions.*;

import org.junit.jupiter.api.Test;

class MetricsTest {
    @Test void perfectRankingHasPrAucOne() {
        var r = Metrics.report(new double[]{0.9, 0.8, 0.2, 0.1}, new boolean[]{true, true, false, false}, 0.5);
        assertThat(r.prAuc()).isCloseTo(1.0, within(1e-9));
        assertThat(r.precision()).isEqualTo(1.0); assertThat(r.recall()).isEqualTo(1.0);
        assertThat(r.brier()).isCloseTo((0.01 + 0.04 + 0.04 + 0.01) / 4, within(1e-9));
    }

    @Test void noWarningsMeansPrecisionNaNNotOne() {
        var r = Metrics.report(new double[]{0.1, 0.2}, new boolean[]{true, false}, 0.5);
        assertThat(r.recall()).isZero();
        assertThat(r.precision()).isNaN();
    }
}
```

```java
package com.payshield.mltraining.train;

import static org.assertj.core.api.Assertions.assertThat;

import com.payshield.mltraining.dataset.*;
import com.payshield.riskmodel.artifact.ModelArtifacts;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TrainerTest {
    @TempDir Path out;

    @Test void trainsBeatsPrevalenceAndWritesVerifiableArtifact() throws Exception {
        var cfg = DatasetGenerator.Config.defaults(42).withHorizon(Duration.ofDays(6));
        var data = new DatasetGenerator().generate(cfg);
        var splits = Splitter.split(data, cfg.start(), Duration.ofDays(4), Duration.ofDays(1), Duration.ofHours(1));
        var result = new Trainer().train(splits, "risk-lr-test", cfg);
        assertThat(result.test().prAuc()).isGreaterThan(result.test().prevalence() * 1.5);
        ModelArtifacts.write(out, result.model(), result.manifest());
        assertThat(ModelArtifacts.readManifest(out).modelSha256()).hasSize(64);
    }

    @Test void shuffledLabelsDoNotBeatChance() {                          // structural-leakage canary
        var cfg = DatasetGenerator.Config.defaults(42).withHorizon(Duration.ofDays(6));
        var splits = Splitter.split(new DatasetGenerator().generate(cfg), cfg.start(), Duration.ofDays(4), Duration.ofDays(1), Duration.ofHours(1));
        var result = new Trainer().train(Trainer.shuffleTrainLabels(splits, 9), "risk-lr-shuffled", cfg);
        assertThat(result.test().prAuc()).isLessThan(result.test().prevalence() * 1.3);
    }
}
```

**Step 2: Run** → FAIL.

**Step 3: Implement calibration, artifact and metrics**

```java
package com.payshield.riskmodel.calibration;

/** Platt scaling on logit(raw score), fitted by Newton–Raphson with Platt's target smoothing. */
public record PlattCalibrator(double a, double b) {
    public double apply(double raw) { return sigmoid(a * logit(raw) + b); }

    public static PlattCalibrator fit(double[] raw, boolean[] y) {
        int n = raw.length; long pos = 0;
        for (boolean v : y) if (v) pos++;
        double hi = (pos + 1.0) / (pos + 2.0), lo = 1.0 / (n - pos + 2.0);
        double a = 1, b = 0;
        for (int iter = 0; iter < 100; iter++) {
            double g1 = 0, g2 = 0, h11 = 1e-9, h22 = 1e-9, h12 = 0;
            for (int i = 0; i < n; i++) {
                double x = logit(raw[i]), p = sigmoid(a * x + b), t = y[i] ? hi : lo, d = p - t, w = p * (1 - p);
                g1 += d * x; g2 += d; h11 += w * x * x; h22 += w; h12 += w * x;
            }
            double det = h11 * h22 - h12 * h12;
            double da = (h22 * g1 - h12 * g2) / det, db = (h11 * g2 - h12 * g1) / det;
            a -= da; b -= db;
            if (Math.abs(da) < 1e-10 && Math.abs(db) < 1e-10) break;
        }
        return new PlattCalibrator(a, b);
    }
    static double logit(double p) { double q = Math.min(1 - 1e-7, Math.max(1e-7, p)); return Math.log(q / (1 - q)); }
    static double sigmoid(double z) { return 1 / (1 + Math.exp(-z)); }
}
```

```java
package com.payshield.riskmodel.artifact;

import com.payshield.riskmodel.FeatureEncoder;
import java.time.Instant;
import java.util.*;

/** Frozen with the model: feature order, preprocessing, calibration, provenance, metrics and integrity hash. */
public record ModelManifest(String modelVersion, Instant createdAt, String tribuoVersion, List<String> featureOrder,
                            FeatureEncoder.Imputation imputation, double[] standardizerMeans, double[] standardizerStds,
                            String calibration, double plattA, double plattB, String positiveLabel, int labelDeadlineSeconds,
                            Map<String, Object> dataset, Map<String, Object> metrics, String modelSha256) {}
```

```java
package com.payshield.riskmodel.artifact;
public class ModelLoadException extends Exception { public ModelLoadException(String msg, Throwable cause) { super(msg, cause); } }
```

```java
package com.payshield.riskmodel.artifact;

import com.payshield.riskmodel.FeatureEncoder;
import java.io.IOException;
import java.nio.file.*;
import java.security.*;
import java.util.HexFormat;
import org.tribuo.Model;
import org.tribuo.classification.Label;
import tools.jackson.databind.json.JsonMapper;

/** Artifact layout: <dir>/model.tribuo (Tribuo protobuf) + <dir>/manifest.json. */
public final class ModelArtifacts {
    public static final String MODEL_FILE = "model.tribuo", MANIFEST_FILE = "manifest.json";
    private static final JsonMapper JSON = JsonMapper.builder().findAndAddModules().build();
    private ModelArtifacts() {}

    public static void write(Path dir, Model<Label> model, ModelManifest manifestWithoutHash) throws IOException {
        Files.createDirectories(dir);
        Path modelFile = dir.resolve(MODEL_FILE);
        model.serializeToFile(modelFile);
        var m = manifestWithoutHash;
        var withHash = new ModelManifest(m.modelVersion(), m.createdAt(), m.tribuoVersion(), m.featureOrder(), m.imputation(), m.standardizerMeans(),
            m.standardizerStds(), m.calibration(), m.plattA(), m.plattB(), m.positiveLabel(), m.labelDeadlineSeconds(), m.dataset(), m.metrics(), sha256(modelFile));
        Files.writeString(dir.resolve(MANIFEST_FILE), JSON.writerWithDefaultPrettyPrinter().writeValueAsString(withHash));
    }

    public static ModelManifest readManifest(Path dir) throws IOException { return JSON.readValue(Files.readString(dir.resolve(MANIFEST_FILE)), ModelManifest.class); }

    /** Verifies integrity and schema compatibility BEFORE deserialising (trusted-artifact rule). */
    public static Loaded load(Path dir) throws ModelLoadException {
        try {
            var manifest = readManifest(dir);
            if (!sha256(dir.resolve(MODEL_FILE)).equals(manifest.modelSha256())) throw new ModelLoadException("model checksum mismatch", null);
            if (!FeatureEncoder.FEATURE_ORDER.equals(manifest.featureOrder())) throw new ModelLoadException("feature order mismatch", null);
            if (!manifest.tribuoVersion().startsWith("4.3.")) throw new ModelLoadException("unsupported tribuo version " + manifest.tribuoVersion(), null);
            Model<Label> model = Model.deserializeFromFile(dir.resolve(MODEL_FILE)).castModel(Label.class);
            return new Loaded(model, manifest);
        } catch (ModelLoadException e) {
            throw e;
        } catch (Exception e) {
            throw new ModelLoadException("model load failed: " + e.getClass().getSimpleName(), e);
        }
    }
    public record Loaded(Model<Label> model, ModelManifest manifest) {}

    static String sha256(Path p) throws IOException {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(p))); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
}
```

```java
package com.payshield.mltraining.train;

import java.util.*;

public final class Metrics {
    public record Report(int n, double prevalence, double threshold, double precision, double recall, double prAuc, double brier,
                         long warned, long missedIncidents, long falseWarnings) {}
    private Metrics() {}

    public static Report report(double[] p, boolean[] y, double threshold) {
        int n = p.length; long pos = 0, tp = 0, fp = 0, fn = 0; double brier = 0;
        for (int i = 0; i < n; i++) {
            if (y[i]) pos++;
            boolean warn = p[i] >= threshold;
            if (warn && y[i]) tp++; else if (warn) fp++; else if (y[i]) fn++;
            brier += Math.pow(p[i] - (y[i] ? 1 : 0), 2);
        }
        double precision = tp + fp == 0 ? Double.NaN : tp / (double) (tp + fp);
        double recall = pos == 0 ? Double.NaN : tp / (double) pos;
        return new Report(n, pos / (double) n, threshold, precision, recall, averagePrecision(p, y), brier / n, tp + fp, fn, fp);
    }

    /** Average precision (step-wise PR-AUC). */
    static double averagePrecision(double[] p, boolean[] y) {
        Integer[] idx = new Integer[p.length];
        for (int i = 0; i < idx.length; i++) idx[i] = i;
        Arrays.sort(idx, (a, b) -> Double.compare(p[b], p[a]));
        long pos = 0; for (boolean v : y) if (v) pos++;
        if (pos == 0) return Double.NaN;
        double ap = 0; long tp = 0;
        for (int k = 0; k < idx.length; k++) if (y[idx[k]]) { tp++; ap += tp / (double) (k + 1); }
        return ap / pos;
    }
}
```

**Step 4: Implement the trainer**

```java
package com.payshield.mltraining.train;

import com.payshield.mltraining.dataset.*;
import com.payshield.riskmodel.*;
import com.payshield.riskmodel.artifact.ModelManifest;
import com.payshield.riskmodel.calibration.PlattCalibrator;
import java.time.Instant;
import java.util.*;
import org.tribuo.*;
import org.tribuo.classification.*;
import org.tribuo.classification.sgd.linear.LogisticRegressionTrainer;
import org.tribuo.impl.ArrayExample;
import org.tribuo.provenance.SimpleDataSourceProvenance;

public final class Trainer {
    public static final String POSITIVE = "DELAYED", NEGATIVE = "ON_TIME";
    static final String[] NAMES = FeatureEncoder.FEATURE_ORDER.toArray(String[]::new);
    public record Result(Model<Label> model, ModelManifest manifest, Metrics.Report validation, Metrics.Report test,
                         double[] testScores, boolean[] testLabels) {}

    public Result train(Splits s, String version, DatasetGenerator.Config cfg) {
        var imputation = medians(s.train());
        var encodedTrain = s.train().stream().map(e -> FeatureEncoder.encode(e.features(), imputation)).toList();
        var std = Standardizer.fit(encodedTrain);
        var factory = new LabelFactory();
        var ds = new MutableDataset<Label>(new SimpleDataSourceProvenance("payshield-sim-seed-" + cfg.seed(), factory), factory);
        for (int i = 0; i < s.train().size(); i++)
            ds.add(new ArrayExample<>(new Label(s.train().get(i).delayed() ? POSITIVE : NEGATIVE), NAMES, std.apply(encodedTrain.get(i))));
        Model<Label> model = new LogisticRegressionTrainer().train(ds);

        var cal = PlattCalibrator.fit(raw(model, s.validation(), imputation, std), labels(s.validation()));
        double[] valP = calibrated(model, s.validation(), imputation, std, cal), testP = calibrated(model, s.test(), imputation, std, cal);
        var val = Metrics.report(valP, labels(s.validation()), 0.60);
        var test = Metrics.report(testP, labels(s.test()), 0.60);

        var manifest = new ModelManifest(version, Instant.now(), "4.3.2", FeatureEncoder.FEATURE_ORDER, imputation, std.means(), std.stds(),
            "platt", cal.a(), cal.b(), POSITIVE, 60,
            Map.of("seed", cfg.seed(), "start", cfg.start().toString(), "horizonDays", cfg.horizon().toDays(),
                   "trainRows", s.train().size(), "validationRows", s.validation().size(), "testRows", s.test().size()),
            Map.of("validation", val, "test", test), null);
        return new Result(model, manifest, val, test, testP, labels(s.test()));
    }

    static FeatureEncoder.Imputation medians(List<Example> train) {
        var present = train.stream().map(Example::features).filter(f -> !f.providerMetricsMissing()).toList();
        return new FeatureEncoder.Imputation(median(present, f -> f.providerLatencyP95Ms()), median(present, f -> f.providerTimeoutRate5m()),
                                             median(present, f -> f.providerConfirmationDelayRate15m()));
    }
    private static double median(List<PaymentFeatures> fs, java.util.function.Function<PaymentFeatures, Double> g) {
        double[] xs = fs.stream().mapToDouble(f -> g.apply(f)).sorted().toArray();
        return xs.length == 0 ? 0 : xs[xs.length / 2];
    }
    static double[] raw(Model<Label> m, List<Example> xs, FeatureEncoder.Imputation imp, Standardizer std) {
        return xs.stream().mapToDouble(e -> m.predict(new ArrayExample<>(LabelFactory.UNKNOWN_LABEL, NAMES, std.apply(FeatureEncoder.encode(e.features(), imp))))
            .getOutputScores().get(POSITIVE).getScore()).toArray();
    }
    static double[] calibrated(Model<Label> m, List<Example> xs, FeatureEncoder.Imputation imp, Standardizer std, PlattCalibrator cal) {
        return Arrays.stream(raw(m, xs, imp, std)).map(cal::apply).toArray();
    }
    static boolean[] labels(List<Example> xs) { boolean[] y = new boolean[xs.size()]; for (int i = 0; i < y.length; i++) y[i] = xs.get(i).delayed(); return y; }

    public static Splits shuffleTrainLabels(Splits s, long seed) {
        var labels = new ArrayList<>(s.train().stream().map(Example::delayed).toList());
        Collections.shuffle(labels, new Random(seed));
        var shuffled = new ArrayList<Example>();
        for (int i = 0; i < s.train().size(); i++) { var e = s.train().get(i); shuffled.add(new Example(e.initiatedAt(), e.features(), labels.get(i), e.activeEpisodes(), e.degraded())); }
        return new Splits(shuffled, s.validation(), s.test());
    }
}
```

**Step 5: Implement the CLI**

```java
package com.payshield.mltraining;

import com.payshield.mltraining.dataset.*;
import com.payshield.mltraining.train.*;
import com.payshield.riskmodel.artifact.ModelArtifacts;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;

public final class Cli {
    public static void main(String[] args) throws Exception {
        var opts = parse(args);
        long seed = Long.parseLong(opts.getOrDefault("seed", "42"));
        var cfg = DatasetGenerator.Config.defaults(seed);
        switch (args.length == 0 ? "help" : args[0]) {
            case "generate" -> { var data = new DatasetGenerator().generate(cfg); CsvWriter.write(Path.of(opts.getOrDefault("out", "ml-training/out/dataset.csv")), data);
                                 System.out.printf("rows=%d prevalence=%.4f%n", data.size(), data.stream().filter(Example::delayed).count() / (double) data.size()); }
            case "train" -> {
                var splits = Splitter.split(new DatasetGenerator().generate(cfg), cfg.start(), Duration.ofDays(9), Duration.ofDays(2), Duration.ofHours(1));
                var r = new Trainer().train(splits, opts.getOrDefault("version", "risk-lr-v1"), cfg);
                ModelArtifacts.write(Path.of(opts.getOrDefault("out", "app/src/main/resources/models/risk-lr-v1")), r.model(), r.manifest());
                System.out.println("validation " + r.validation());
                System.out.println("test       " + r.test());
            }
            case "evaluate" -> Evaluation.run(cfg, Path.of(opts.getOrDefault("report", "docs/evaluation-results.md")));   // Task 2.11
            case "benchmark" -> com.payshield.mltraining.benchmark.Benchmark.run(cfg, Path.of(opts.getOrDefault("report", "docs/evaluation-results.md"))); // Task 4.3
            default -> System.out.println("usage: generate|train|evaluate|benchmark [--seed 42] [--out path] [--version v] [--report path]");
        }
    }
    static Map<String, String> parse(String[] args) {
        var m = new HashMap<String, String>();
        for (int i = 1; i + 1 < args.length; i += 2) if (args[i].startsWith("--")) m.put(args[i].substring(2), args[i + 1]);
        return m;
    }
}
```

(Leave `evaluate` and `benchmark` as `UnsupportedOperationException("Task 2.11")` / `("Task 4.3")` stubs until those tasks.)

**Step 6: Run** — `.\mvnw.cmd -pl risk-model,ml-training -am test` → PASS (TrainerTest may take about 30 s).

**Step 7: Produce the committed artifact with JDK 21**

```powershell
$java21 = 'C:\Program Files\Eclipse Adoptium\jdk-21.0.13.10002-hotspot\bin\java.exe'
.\mvnw.cmd -q -pl ml-training -am package '-DskipTests'
& $java21 -jar ml-training\target\ml-training-0.1.0-SNAPSHOT.jar train --seed 42 --version risk-lr-v1 --out app\src\main\resources\models\risk-lr-v1
Get-ChildItem app\src\main\resources\models\risk-lr-v1
```

Expected: `model.tribuo` and `manifest.json`, plus printed validation/test reports. Copy the printed numbers into the commit message body. **Do not tune on the test split.**

**Step 8: Commit** — `git add risk-model ml-training app/src/main/resources/models && git commit -m "feat(ml): Tribuo LR with Platt calibration, metrics and integrity-checked artifact risk-lr-v1"`

### Task 2.6: `TribuoRiskPredictor` with local explanations

**Files:**
- Create: `risk-model/src/main/java/com/payshield/riskmodel/tribuo/TribuoRiskPredictor.java`
- Test: `risk-model/src/test/java/com/payshield/riskmodel/tribuo/TribuoRiskPredictorTest.java` (+ `risk-model/src/test/java/com/payshield/riskmodel/tribuo/TestArtifacts.java`, which trains a tiny LR on synthetic encoded rows and writes an artifact with `ModelArtifacts.write`)

**Step 1: Write the failing test**

```java
package com.payshield.riskmodel.tribuo;

import static org.assertj.core.api.Assertions.*;

import com.payshield.riskmodel.*;
import com.payshield.riskmodel.artifact.*;
import java.nio.file.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

class TribuoRiskPredictorTest {
    @TempDir static Path dir;
    static TribuoRiskPredictor predictor;
    static final PaymentFeatures HEALTHY = new PaymentFeatures(80, 0, 120, 0.0, 250.0, 0.0, 0.0, 2_000, 50_000, 13);
    static final PaymentFeatures SLOW_MERCHANT = new PaymentFeatures(80, 0, 4_000, 0.0, 250.0, 0.0, 0.0, 2_000, 50_000, 13);

    @BeforeAll static void load() throws Exception { TestArtifacts.writeMerchantLatencyModel(dir); predictor = TribuoRiskPredictor.load(dir); }

    @Test void degradedMerchantScoresHigherWithMatchingReason() {
        var healthy = predictor.predict(HEALTHY); var slow = predictor.predict(SLOW_MERCHANT);
        assertThat(slow.riskIndex()).isGreaterThan(healthy.riskIndex());
        assertThat(slow.reasons()).contains(ReasonCode.MERCHANT_RESPONSE_DEGRADED);
        assertThat(slow.modelVersion()).isEqualTo("risk-lr-test");
        assertThat(slow.probability()).isBetween(0.0, 1.0);
    }

    @Test void deterministic() { assertThat(predictor.predict(SLOW_MERCHANT)).isEqualTo(predictor.predict(SLOW_MERCHANT)); }

    @Test void missingProviderMetricsAlwaysReported() {
        var p = predictor.predict(new PaymentFeatures(80, 0, 120, 0.0, null, null, null, 2_000, 50_000, 13));
        assertThat(p.reasons()).contains(ReasonCode.PROVIDER_METRICS_MISSING);
    }

    @Test void tamperedModelIsRefused(@TempDir Path copy) throws Exception {
        TestArtifacts.writeMerchantLatencyModel(copy);
        Files.write(copy.resolve(ModelArtifacts.MODEL_FILE), new byte[]{1, 2, 3}, StandardOpenOption.APPEND);
        assertThatThrownBy(() -> TribuoRiskPredictor.load(copy)).isInstanceOf(ModelLoadException.class).hasMessageContaining("checksum");
    }
}
```

**Step 2: Run** → FAIL.

**Step 3: Implement**

```java
package com.payshield.riskmodel.tribuo;

import com.oracle.labs.mlrg.olcut.util.Pair;
import com.payshield.riskmodel.*;
import com.payshield.riskmodel.artifact.*;
import com.payshield.riskmodel.calibration.PlattCalibrator;
import java.nio.file.Path;
import java.util.*;
import org.tribuo.Model;
import org.tribuo.classification.*;
import org.tribuo.impl.ArrayExample;

/**
 * Thread-safe for prediction (immutable state; Tribuo LinearSGDModel.predict is read-only).
 * Explanation = per-feature contribution (w_DELAYED − w_ON_TIME) × z, relative to the training mean (z = 0).
 */
public final class TribuoRiskPredictor implements RiskPredictor {
    private static final String[] NAMES = FeatureEncoder.FEATURE_ORDER.toArray(String[]::new);
    private static final double REASON_MIN_CONTRIBUTION = 0.25;   // logit units
    private static final Map<String, ReasonCode> FEATURE_REASON = Map.of(
        "client_rtt_p95_log", ReasonCode.CLIENT_CONNECTION_UNSTABLE, "client_request_error_rate", ReasonCode.CLIENT_CONNECTION_UNSTABLE,
        "merchant_latency_p95_log", ReasonCode.MERCHANT_RESPONSE_DEGRADED, "merchant_error_rate_5m", ReasonCode.MERCHANT_ERRORS_ELEVATED,
        "provider_latency_p95_log", ReasonCode.PROVIDER_RESPONSE_SLOW, "provider_timeout_rate_5m", ReasonCode.RECENT_PROVIDER_TIMEOUTS,
        "provider_confirmation_delay_rate_15m", ReasonCode.CONFIRMATION_DELAYS_ELEVATED, "provider_metrics_missing", ReasonCode.PROVIDER_METRICS_MISSING);

    private final Model<Label> model; private final ModelManifest manifest; private final Standardizer std;
    private final PlattCalibrator cal; private final double[] delta;

    private TribuoRiskPredictor(Model<Label> model, ModelManifest manifest) {
        this.model = model; this.manifest = manifest;
        this.std = new Standardizer(manifest.standardizerMeans(), manifest.standardizerStds());
        this.cal = new PlattCalibrator(manifest.plattA(), manifest.plattB());
        this.delta = deltaWeights(model, manifest.positiveLabel());
    }

    public static TribuoRiskPredictor load(Path dir) throws ModelLoadException {
        var loaded = ModelArtifacts.load(dir);
        return new TribuoRiskPredictor(loaded.model(), loaded.manifest());
    }

    @Override public String version() { return manifest.modelVersion(); }

    @Override
    public RiskPrediction predict(PaymentFeatures f) {
        double[] z = std.apply(FeatureEncoder.encode(f, manifest.imputation()));
        double raw = model.predict(new ArrayExample<>(LabelFactory.UNKNOWN_LABEL, NAMES, z)).getOutputScores().get(manifest.positiveLabel()).getScore();
        double p = cal.apply(raw);
        var ranked = new ArrayList<Integer>();
        for (int i = 0; i < z.length; i++) if (delta[i] * z[i] > REASON_MIN_CONTRIBUTION && FEATURE_REASON.containsKey(NAMES[i])) ranked.add(i);
        ranked.sort((a, b) -> Double.compare(delta[b] * z[b], delta[a] * z[a]));
        var reasons = new LinkedHashSet<ReasonCode>();
        ranked.stream().limit(3).forEach(i -> reasons.add(FEATURE_REASON.get(NAMES[i])));
        if (f.providerMetricsMissing()) reasons.add(ReasonCode.PROVIDER_METRICS_MISSING);
        return new RiskPrediction((int) Math.round(p * 100), p, List.copyOf(reasons), manifest.modelVersion());
    }

    private static double[] deltaWeights(Model<Label> model, String positive) {
        Map<String, List<Pair<String, Double>>> top = model.getTopFeatures(-1);
        Map<String, Double> pos = toMap(top.get(positive));
        Map<String, Double> neg = top.entrySet().stream().filter(e -> !e.getKey().equals(positive)).findFirst().map(e -> toMap(e.getValue())).orElse(Map.of());
        double[] d = new double[NAMES.length];
        for (int i = 0; i < NAMES.length; i++) d[i] = pos.getOrDefault(NAMES[i], 0.0) - neg.getOrDefault(NAMES[i], 0.0);
        return d;
    }
    private static Map<String, Double> toMap(List<Pair<String, Double>> pairs) {
        var m = new HashMap<String, Double>();
        if (pairs != null) pairs.forEach(p -> m.put(p.getA(), p.getB()));
        return m;
    }
}
```

**Step 4: Run** → PASS. **Step 5: Commit** — `git add risk-model && git commit -m "feat(risk-model): Tribuo predictor with checksum/schema-verified loading and reason codes"`

### Task 2.7: App telemetry — probes, rolling windows, provider outcome stats, feature collector

**Files:**
- Create: `app/src/main/java/com/payshield/risk/telemetry/{HealthWindow.java,HealthWindows.java,HealthProbeJob.java,ProviderOutcomeStats.java,ClientProbe.java}`
- Create: `app/src/main/java/com/payshield/risk/{RiskProperties.java,HealthFeatureCollector.java,CollectedFeatures.java}`
- Create: `app/src/main/java/com/payshield/config/SchedulingConfig.java`
- Create: `app/src/main/java/com/payshield/web/ClientHealthController.java` (`GET /api/v1/client-health/ping` → 204)
- Test: `app/src/test/java/com/payshield/risk/telemetry/HealthWindowTest.java`, `app/src/test/java/com/payshield/risk/HealthFeatureCollectorIT.java`

**Step 1: Write the failing tests**

```java
package com.payshield.risk.telemetry;

import static org.assertj.core.api.Assertions.*;

import java.time.*;
import org.junit.jupiter.api.Test;

class HealthWindowTest {
    static final Instant T = Instant.parse("2026-11-27T10:00:00Z");

    @Test void p95ErrorRateConsecutiveFailuresAndAge() {
        var w = new HealthWindow(Duration.ofMinutes(5));
        for (int i = 0; i < 20; i++) w.record(T.plusSeconds(i * 5), 100 + i, true);
        w.record(T.plusSeconds(100), 5_000, false); w.record(T.plusSeconds(105), 5_000, false); w.record(T.plusSeconds(110), 5_000, false);
        Instant now = T.plusSeconds(112);
        assertThat(w.p95LatencyMs(now).orElseThrow()).isEqualTo(5_000);
        assertThat(w.errorRate(now, Duration.ofSeconds(60)).orElseThrow()).isCloseTo(3 / 12.0, within(1e-9));
        assertThat(w.consecutiveFailures()).isEqualTo(3);
        assertThat(w.ageMs(now)).isEqualTo(2_000);
    }

    @Test void emptyWindowIsUnknownNotHealthy() {
        var w = new HealthWindow(Duration.ofMinutes(5));
        assertThat(w.p95LatencyMs(T)).isEmpty();
        assertThat(w.ageMs(T)).isEqualTo(Long.MAX_VALUE);
    }

    @Test void oldSamplesExpire() {
        var w = new HealthWindow(Duration.ofMinutes(5));
        w.record(T, 9_000, true);
        w.record(T.plusSeconds(400), 100, true);
        assertThat(w.p95LatencyMs(T.plusSeconds(400)).orElseThrow()).isEqualTo(100);
    }
}
```

```java
package com.payshield.risk;

import static org.assertj.core.api.Assertions.assertThat;

import com.payshield.riskmodel.ReasonCode;
import com.payshield.risk.telemetry.*;
import com.payshield.support.*;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;

class HealthFeatureCollectorIT extends IntegrationTestBase {
    @Autowired HealthFeatureCollector collector; @Autowired HealthWindows windows;

    @BeforeEach void clear() { windows.clear(); }
    void healthyProbes() {
        for (int i = 12; i >= 0; i--) {
            windows.merchant().record(clock.instant().minusSeconds(i * 5L), 120, true);
            windows.provider().record(clock.instant().minusSeconds(i * 5L), 250, true);
        }
    }

    @Test void completeFeaturesWhenFresh() {
        healthyProbes();
        var c = collector.collect(50_000, new ClientProbe(List.of(80L, 90L, 85L), 0, 3), clock.instant());
        assertThat(c.features()).isPresent();
        assertThat(c.hardOutage()).isFalse();
        assertThat(c.features().get().merchantLatencyP95Ms()).isEqualTo(120);
    }

    @Test void staleTelemetryIsReportedNotScored() {
        healthyProbes();
        clock.advance(Duration.ofSeconds(20));
        var c = collector.collect(50_000, new ClientProbe(List.of(80L), 0, 1), clock.instant());
        assertThat(c.features()).isEmpty();
        assertThat(c.issues()).contains(ReasonCode.TELEMETRY_STALE);
    }

    @Test void missingClientProbeIsMissingTelemetry() {
        healthyProbes();
        var c = collector.collect(50_000, null, clock.instant());
        assertThat(c.features()).isEmpty();
        assertThat(c.issues()).contains(ReasonCode.TELEMETRY_MISSING);
    }

    @Test void threeMerchantFailuresIsHardOutage() {
        healthyProbes();
        for (int i = 2; i >= 0; i--) windows.merchant().record(clock.instant().minusMillis(i), 5_000, false);
        var c = collector.collect(50_000, new ClientProbe(List.of(80L), 0, 1), clock.instant());
        assertThat(c.hardOutage()).isTrue();
        assertThat(c.outageReasons()).contains(ReasonCode.MERCHANT_OUTAGE);
    }

    @Test void providerStatsMissingWithFewAttempts() {
        healthyProbes();
        var c = collector.collect(50_000, new ClientProbe(List.of(80L), 0, 1), clock.instant());
        assertThat(c.features().orElseThrow().providerMetricsMissing()).isTrue();   // < 5 recent attempts → not "0 % timeouts"
    }
}
```

**Step 2: Run** → FAIL.

**Step 3: Implement**

```java
package com.payshield.risk;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("payshield.risk")
public record RiskProperties(Duration assessmentTtl, Duration telemetryStaleAfter, Duration recheckCooldown, Duration inferenceBudget,
                             Bands bands, HardOutage hardOutage, Duration probeInterval, String modelLocation) {
    public record Bands(int mediumFrom, int highFrom) {}
    public record HardOutage(int consecutiveFailures, double errorRate, Duration window) {}
    public RiskProperties {
        if (assessmentTtl == null) assessmentTtl = Duration.ofSeconds(30);
        if (telemetryStaleAfter == null) telemetryStaleAfter = Duration.ofSeconds(15);
        if (recheckCooldown == null) recheckCooldown = Duration.ofSeconds(5);
        if (inferenceBudget == null) inferenceBudget = Duration.ofMillis(250);
        if (bands == null) bands = new Bands(30, 60);
        if (hardOutage == null) hardOutage = new HardOutage(3, 0.5, Duration.ofSeconds(60));
        if (probeInterval == null) probeInterval = Duration.ofSeconds(5);
        if (modelLocation == null) modelLocation = "classpath:models/risk-lr-v1/";
    }
}
```

```java
package com.payshield.risk.telemetry;

import java.time.*;
import java.util.*;

/** Thread-safe rolling window of probe samples. Empty ≠ healthy: callers get Optional/MAX_VALUE. */
public final class HealthWindow {
    private record Sample(Instant at, long latencyMs, boolean ok) {}
    private final Deque<Sample> samples = new ArrayDeque<>();
    private final Duration retention;
    public HealthWindow(Duration retention) { this.retention = retention; }

    public synchronized void record(Instant at, long latencyMs, boolean ok) {
        samples.addLast(new Sample(at, latencyMs, ok));
        while (!samples.isEmpty() && samples.peekFirst().at().isBefore(at.minus(retention))) samples.removeFirst();
    }
    public synchronized OptionalDouble p95LatencyMs(Instant now) {
        long[] xs = samples.stream().filter(s -> !s.at().isBefore(now.minus(retention))).mapToLong(Sample::latencyMs).sorted().toArray();
        return xs.length == 0 ? OptionalDouble.empty() : OptionalDouble.of(xs[(int) Math.min(xs.length - 1, Math.ceil(0.95 * xs.length) - 1)]);
    }
    public synchronized OptionalDouble errorRate(Instant now, Duration window) {
        var xs = samples.stream().filter(s -> !s.at().isBefore(now.minus(window))).toList();
        return xs.isEmpty() ? OptionalDouble.empty() : OptionalDouble.of(xs.stream().filter(s -> !s.ok()).count() / (double) xs.size());
    }
    public synchronized int consecutiveFailures() {
        int n = 0;
        for (var it = samples.descendingIterator(); it.hasNext() && !it.next().ok(); ) n++;
        return n;
    }
    public synchronized long ageMs(Instant now) { return samples.isEmpty() ? Long.MAX_VALUE : Duration.between(samples.peekLast().at(), now).toMillis(); }
    public synchronized void clear() { samples.clear(); }
}
```

```java
package com.payshield.risk.telemetry;

import java.time.Duration;
import org.springframework.stereotype.Component;

/** In-memory by design: after a restart the app reports UNKNOWN until fresh probes arrive (truthful). */
@Component
public class HealthWindows {
    private final HealthWindow merchant = new HealthWindow(Duration.ofMinutes(5)), provider = new HealthWindow(Duration.ofMinutes(5));
    public HealthWindow merchant() { return merchant; }
    public HealthWindow provider() { return provider; }
    public void clear() { merchant.clear(); provider.clear(); }
}
```

```java
package com.payshield.risk.telemetry;

import com.payshield.payment.provider.PaymentProvider;
import java.time.Clock;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
class HealthProbeJob {
    private final PaymentProvider provider; private final HealthWindows windows; private final Clock clock;
    HealthProbeJob(PaymentProvider provider, HealthWindows windows, Clock clock) { this.provider = provider; this.windows = windows; this.clock = clock; }

    @Scheduled(fixedDelayString = "${payshield.risk.probe-interval:5s}")
    void probe() {
        var m = provider.probeMerchant(); windows.merchant().record(clock.instant(), m.latencyMs(), m.ok());
        var p = provider.probeHealth();   windows.provider().record(clock.instant(), p.latencyMs(), p.ok());
    }
}
```

```java
package com.payshield.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/** Tests set payshield.scheduling.enabled=false and call jobs directly. */
@Configuration
@EnableScheduling
@ConditionalOnProperty(name = "payshield.scheduling.enabled", havingValue = "true", matchIfMissing = true)
class SchedulingConfig {}
```

```java
package com.payshield.risk.telemetry;

import java.sql.Timestamp;
import java.time.*;
import java.util.OptionalDouble;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Provider features from PRIOR attempts only; same causal windows as the training generator. */
@Component
public class ProviderOutcomeStats {
    static final int MIN_OBSERVATIONS = 5;
    private final JdbcClient jdbc;
    ProviderOutcomeStats(JdbcClient jdbc) { this.jdbc = jdbc; }

    public OptionalDouble timeoutRate5m(Instant now) {
        return rate("""
            select count(*) as n, count(*) filter (where initiation_outcome = 'INDETERMINATE') as k
            from payment_attempts where initiated_at >= :from and initiated_at <= :to""", now.minus(Duration.ofMinutes(5)), now.minusSeconds(3));
    }

    public OptionalDouble confirmationDelayRate15m(Instant now, Duration deadline) {
        Instant to = now.minus(deadline);
        return rate("""
            select count(*) as n,
                   count(*) filter (where provider_verified_at is null or provider_verified_at > initiated_at + interval '60 seconds') as k
            from payment_attempts where initiated_at >= :from and initiated_at <= :to""", to.minus(Duration.ofMinutes(15)), to);
    }

    private OptionalDouble rate(String sql, Instant from, Instant to) {
        return jdbc.sql(sql).param("from", Timestamp.from(from)).param("to", Timestamp.from(to))
            .query((rs, i) -> rs.getLong("n") < MIN_OBSERVATIONS ? OptionalDouble.empty() : OptionalDouble.of(rs.getLong("k") / (double) rs.getLong("n")))
            .single();
    }
}
```

> `interval '60 seconds'` mirrors `payshield.payment.confirmation-deadline`. Pass the deadline in seconds as a parameter, `(:deadlineSeconds * interval '1 second')`, so the two cannot drift.

```java
package com.payshield.risk.telemetry;

import java.util.List;

/** Browser-measured RTTs to /api/v1/client-health/ping. Untrusted input: clamp before use. */
public record ClientProbe(List<Long> samplesMs, int failures, int attempts) {
    public ClientProbe {
        samplesMs = samplesMs == null ? List.of() : samplesMs.stream().limit(10).map(v -> Math.clamp(v, 0L, 30_000L)).toList();
        attempts = Math.clamp(attempts, 0, 10);
        failures = Math.clamp(failures, 0, attempts);
    }
}
```

```java
package com.payshield.risk;

import com.payshield.riskmodel.*;
import java.util.*;

public record CollectedFeatures(Optional<PaymentFeatures> features, List<ReasonCode> issues, boolean hardOutage,
                                List<ReasonCode> outageReasons, Map<String, Object> raw) {}
```

```java
package com.payshield.risk;

import com.payshield.payment.PaymentProperties;
import com.payshield.risk.telemetry.*;
import com.payshield.riskmodel.*;
import java.time.*;
import java.util.*;
import org.springframework.stereotype.Component;

@Component
public class HealthFeatureCollector {
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private final HealthWindows windows; private final ProviderOutcomeStats stats; private final RiskProperties props; private final PaymentProperties payment;

    HealthFeatureCollector(HealthWindows windows, ProviderOutcomeStats stats, RiskProperties props, PaymentProperties payment) {
        this.windows = windows; this.stats = stats; this.props = props; this.payment = payment;
    }

    public CollectedFeatures collect(long amountPaise, ClientProbe client, Instant now) {
        var outage = new ArrayList<ReasonCode>();
        var m = windows.merchant(); var p = windows.provider(); var ho = props.hardOutage();
        if (m.consecutiveFailures() >= ho.consecutiveFailures() || m.errorRate(now, ho.window()).orElse(0) >= ho.errorRate() && m.ageMs(now) < ho.window().toMillis())
            outage.add(ReasonCode.MERCHANT_OUTAGE);
        if (p.consecutiveFailures() >= ho.consecutiveFailures()) outage.add(ReasonCode.PROVIDER_UNREACHABLE);

        var issues = new ArrayList<ReasonCode>();
        long age = m.ageMs(now);
        if (age == Long.MAX_VALUE) issues.add(ReasonCode.TELEMETRY_MISSING);
        else if (age > props.telemetryStaleAfter().toMillis()) issues.add(ReasonCode.TELEMETRY_STALE);
        if (client == null || client.attempts() == 0) issues.add(ReasonCode.TELEMETRY_MISSING);

        var raw = new LinkedHashMap<String, Object>();
        raw.put("merchantAgeMs", age == Long.MAX_VALUE ? null : age);
        if (!issues.isEmpty()) return new CollectedFeatures(Optional.empty(), List.copyOf(new LinkedHashSet<>(issues)), !outage.isEmpty(), List.copyOf(outage), raw);

        boolean providerFresh = p.ageMs(now) <= props.telemetryStaleAfter().toMillis();
        Double pLat = providerFresh && p.p95LatencyMs(now).isPresent() ? p.p95LatencyMs(now).getAsDouble() : null;
        var pTo = stats.timeoutRate5m(now); var pDel = stats.confirmationDelayRate15m(now, payment.confirmationDeadline());
        double clientP95 = client.samplesMs().stream().mapToLong(Long::longValue).max().orElse(30_000);
        var f = new PaymentFeatures(clientP95, client.attempts() == 0 ? 1 : client.failures() / (double) client.attempts(),
            m.p95LatencyMs(now).orElseThrow(), m.errorRate(now, Duration.ofMinutes(5)).orElse(0),
            pLat, pTo.isPresent() ? pTo.getAsDouble() : null, pDel.isPresent() ? pDel.getAsDouble() : null,
            age, amountPaise, now.atZone(IST).getHour());
        raw.put("features", f);
        return new CollectedFeatures(Optional.of(f), List.of(), !outage.isEmpty(), List.copyOf(outage), raw);
    }
}
```

`ClientHealthController`: `@GetMapping("/api/v1/client-health/ping") ResponseEntity<Void> ping() { return ResponseEntity.noContent().header("Cache-Control", "no-store").build(); }`

**Step 4: Run** → PASS. **Step 5: Commit** — `git add app/src && git commit -m "feat(risk): health probes, causal provider stats and freshness-aware feature collection"`

### Task 2.8: Risk service, policy, persistence and `POST /api/v1/topups/{id}/risk`

**Files:**
- Create: `app/src/main/java/com/payshield/risk/{RiskLevel.java,Gate.java,RiskPolicy.java,RiskAssessment.java,RiskAssessmentRepository.java,RiskModelConfig.java,RiskService.java,RiskSignals.java,RiskApiController.java,RiskModelHealthIndicator.java}`
- Test: `app/src/test/java/com/payshield/risk/RiskPolicyTest.java`, `app/src/test/java/com/payshield/risk/RiskApiIT.java`

**Step 1: Write the failing policy test**

```java
package com.payshield.risk;

import static org.assertj.core.api.Assertions.assertThat;

import com.payshield.riskmodel.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class RiskPolicyTest {
    final RiskPolicy policy = new RiskPolicy(new RiskProperties(null, null, null, null, null, null, null, null));
    static final PaymentFeatures F = new PaymentFeatures(80, 0, 120, 0.0, 250.0, 0.0, 0.0, 2_000, 50_000, 13);
    static final PaymentFeatures F_NO_PROVIDER = new PaymentFeatures(80, 0, 120, 0.0, null, null, null, 2_000, 50_000, 13);
    static CollectedFeatures ok(PaymentFeatures f) { return new CollectedFeatures(Optional.of(f), List.of(), false, List.of(), Map.of()); }
    static RiskPrediction pred(int idx) { return new RiskPrediction(idx, idx / 100.0, List.of(), "risk-lr-v1"); }

    @Test void bandsAndGates() {
        assertThat(policy.decide(ok(F), f -> pred(10))).extracting(RiskPolicy.Decision::level, RiskPolicy.Decision::gate).containsExactly(RiskLevel.LOW, Gate.PAY);
        assertThat(policy.decide(ok(F), f -> pred(30))).extracting(RiskPolicy.Decision::level, RiskPolicy.Decision::gate).containsExactly(RiskLevel.MEDIUM, Gate.PAY_WITH_CAUTION);
        assertThat(policy.decide(ok(F), f -> pred(60))).extracting(RiskPolicy.Decision::level, RiskPolicy.Decision::gate).containsExactly(RiskLevel.HIGH, Gate.ACKNOWLEDGE_TO_CONTINUE);
    }

    @Test void missingProviderMetricsFloorsAtMedium() {
        var d = policy.decide(ok(F_NO_PROVIDER), f -> pred(5));
        assertThat(d.level()).isEqualTo(RiskLevel.MEDIUM);
        assertThat(d.riskIndex()).isEqualTo(30);
        assertThat(d.telemetryComplete()).isFalse();
    }

    @Test void staleTelemetryIsUnknownWithoutScore() {
        var d = policy.decide(new CollectedFeatures(Optional.empty(), List.of(ReasonCode.TELEMETRY_STALE), false, List.of(), Map.of()), f -> { throw new AssertionError("must not predict"); });
        assertThat(d.level()).isEqualTo(RiskLevel.UNKNOWN);
        assertThat(d.riskIndex()).isNull();
        assertThat(d.gate()).isEqualTo(Gate.ACKNOWLEDGE_TO_CONTINUE);
    }

    @Test void hardOutageBlocksRegardlessOfModel() {
        var d = policy.decide(new CollectedFeatures(Optional.of(F), List.of(), true, List.of(ReasonCode.MERCHANT_OUTAGE), Map.of()), f -> pred(1));
        assertThat(d.gate()).isEqualTo(Gate.BLOCKED);
        assertThat(d.hardOutage()).isTrue();
        assertThat(d.reasons()).containsExactly(ReasonCode.MERCHANT_OUTAGE);
    }
}
```

**Step 2: Run** → FAIL.

**Step 3: Implement policy, model wiring and the service**

```java
package com.payshield.risk;
public enum RiskLevel { LOW, MEDIUM, HIGH, UNKNOWN }
```

```java
package com.payshield.risk;

/** D3 graduated consent. */
public enum Gate {
    PAY("PROCEED"), PAY_WITH_CAUTION("PROCEED_WITH_CAUTION"), ACKNOWLEDGE_TO_CONTINUE("RECHECK_BEFORE_PAYING"), BLOCKED("PAYMENT_UNAVAILABLE");
    public final String recommendation;
    Gate(String recommendation) { this.recommendation = recommendation; }

    public static Gate of(RiskLevel level, boolean hardOutage) {
        if (hardOutage) return BLOCKED;
        return switch (level) { case LOW -> PAY; case MEDIUM -> PAY_WITH_CAUTION; case HIGH, UNKNOWN -> ACKNOWLEDGE_TO_CONTINUE; };
    }
}
```

```java
package com.payshield.risk;

import com.payshield.riskmodel.*;
import java.util.*;
import java.util.function.Function;

public final class RiskPolicy {
    public record Decision(Integer riskIndex, RiskLevel level, boolean hardOutage, List<ReasonCode> reasons, String modelVersion, boolean telemetryComplete, Gate gate) {}
    private final RiskProperties props;
    public RiskPolicy(RiskProperties props) { this.props = props; }

    public Decision decide(CollectedFeatures c, Function<PaymentFeatures, RiskPrediction> predictor) {
        if (c.hardOutage()) return new Decision(null, RiskLevel.HIGH, true, c.outageReasons(), RuleBasedRiskPredictor.VERSION, false, Gate.BLOCKED);
        if (c.features().isEmpty()) return new Decision(null, RiskLevel.UNKNOWN, false, c.issues(), "none", false, Gate.ACKNOWLEDGE_TO_CONTINUE);
        var f = c.features().get();
        var p = predictor.apply(f);
        int index = p.riskIndex();
        var level = band(index);
        if (f.providerMetricsMissing() && level == RiskLevel.LOW) { level = RiskLevel.MEDIUM; index = Math.max(index, props.bands().mediumFrom()); }
        var reasons = new LinkedHashSet<>(p.reasons());
        if (f.providerMetricsMissing()) reasons.add(ReasonCode.PROVIDER_METRICS_MISSING);
        return new Decision(index, level, false, List.copyOf(reasons), p.modelVersion(), !f.providerMetricsMissing(), Gate.of(level, false));
    }

    RiskLevel band(int index) {
        return index >= props.bands().highFrom() ? RiskLevel.HIGH : index >= props.bands().mediumFrom() ? RiskLevel.MEDIUM : RiskLevel.LOW;
    }
}
```

```java
package com.payshield.risk;

import com.payshield.riskmodel.*;
import com.payshield.riskmodel.artifact.ModelLoadException;
import com.payshield.riskmodel.tribuo.TribuoRiskPredictor;
import java.io.*;
import java.nio.file.*;
import java.util.Optional;
import org.slf4j.*;
import org.springframework.context.annotation.*;
import org.springframework.core.io.ResourceLoader;

@Configuration
class RiskModelConfig {
    private static final Logger log = LoggerFactory.getLogger(RiskModelConfig.class);

    /** Copies the classpath artifact to a temp dir (Tribuo reads files), verifies, loads. Failure → empty → rules fallback. */
    @Bean
    LoadedModel loadedModel(ResourceLoader resources, RiskProperties props) {
        try {
            Path dir = Files.createTempDirectory("payshield-model");
            for (String name : new String[]{"model.tribuo", "manifest.json"})
                try (InputStream in = resources.getResource(props.modelLocation() + name).getInputStream()) { Files.copy(in, dir.resolve(name)); }
            var model = TribuoRiskPredictor.load(dir);
            log.info("risk model loaded version={}", model.version());
            return new LoadedModel(Optional.of(model), null);
        } catch (IOException | ModelLoadException e) {
            log.warn("risk model unavailable, using {} fallback: {}", RuleBasedRiskPredictor.VERSION, e.getMessage());
            return new LoadedModel(Optional.empty(), e.getMessage());
        }
    }

    @Bean RuleBasedRiskPredictor ruleBasedRiskPredictor() { return new RuleBasedRiskPredictor(); }
    @Bean RiskPolicy riskPolicy(RiskProperties props) { return new RiskPolicy(props); }

    public record LoadedModel(Optional<RiskPredictor> model, String failure) {}
}
```

```java
package com.payshield.risk;

import com.payshield.riskmodel.ReasonCode;
import java.time.Instant;
import java.util.*;

public record RiskAssessment(UUID id, UUID intentId, Integer riskIndex, RiskLevel level, boolean hardOutage, List<ReasonCode> reasons,
                             String modelVersion, boolean telemetryComplete, Instant createdAt, Instant expiresAt, Instant acknowledgedAt) {
    public Gate gate() { return Gate.of(level, hardOutage); }
    public boolean expiredAt(Instant now) { return !now.isBefore(expiresAt); }
}
```

```java
package com.payshield.risk;

import com.payshield.riskmodel.ReasonCode;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import java.util.stream.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** JdbcClient because of the JSONB column (see plan §0.1 JSONB rule). */
@Repository
public class RiskAssessmentRepository {
    private final JdbcClient jdbc;
    RiskAssessmentRepository(JdbcClient jdbc) { this.jdbc = jdbc; }

    public void insert(RiskAssessment a, String featuresJson) {
        jdbc.sql("""
            insert into risk_assessments(id,intent_id,features_json,score,level,hard_outage,reason_codes,model_version,telemetry_complete,created_at,expires_at)
            values (:id,:intent,cast(:features as jsonb),:score,:level,:outage,:reasons,:model,:complete,:created,:expires)""")
            .param("id", a.id()).param("intent", a.intentId()).param("features", featuresJson).param("score", a.riskIndex())
            .param("level", a.level().name()).param("outage", a.hardOutage())
            .param("reasons", a.reasons().stream().map(Enum::name).collect(Collectors.joining(",")))
            .param("model", a.modelVersion()).param("complete", a.telemetryComplete())
            .param("created", Timestamp.from(a.createdAt())).param("expires", Timestamp.from(a.expiresAt())).update();
    }

    public Optional<RiskAssessment> latest(UUID intentId) {
        return jdbc.sql("select * from risk_assessments where intent_id = ? order by created_at desc, id limit 1").param(intentId)
            .query((rs, i) -> map(rs)).optional();
    }

    public void acknowledge(UUID id, Instant at) {
        jdbc.sql("update risk_assessments set acknowledged_at = ? where id = ? and acknowledged_at is null").params(Timestamp.from(at), id).update();
    }

    private static RiskAssessment map(ResultSet rs) throws SQLException {
        String codes = rs.getString("reason_codes");
        var reasons = codes.isBlank() ? List.<ReasonCode>of() : Arrays.stream(codes.split(",")).map(ReasonCode::valueOf).toList();
        Timestamp ack = rs.getTimestamp("acknowledged_at");
        return new RiskAssessment(rs.getObject("id", UUID.class), rs.getObject("intent_id", UUID.class), (Integer) rs.getObject("score"),
            RiskLevel.valueOf(rs.getString("level")), rs.getBoolean("hard_outage"), reasons, rs.getString("model_version"),
            rs.getBoolean("telemetry_complete"), rs.getTimestamp("created_at").toInstant(), rs.getTimestamp("expires_at").toInstant(),
            ack == null ? null : ack.toInstant());
    }
}
```

```java
package com.payshield.risk;

import com.payshield.risk.telemetry.ClientProbe;
import com.payshield.riskmodel.*;
import java.util.*;

/** Plain-language signal rows for Screen 2. Uses the SAME thresholds as RuleBasedRiskPredictor. */
public final class RiskSignals {
    public record Signal(String name, String value, String tone) {}
    private RiskSignals() {}

    public static List<Signal> of(CollectedFeatures c) {
        if (c.features().isEmpty()) return List.of(new Signal("Health data", "Unavailable", "unknown"));
        var f = c.features().get();
        return List.of(
            new Signal("Merchant response time", c.outageReasons().contains(ReasonCode.MERCHANT_OUTAGE) ? "Unavailable"
                : f.merchantLatencyP95Ms() > RuleBasedRiskPredictor.MERCHANT_SLOW_MS ? "Degraded" : "Normal",
                c.outageReasons().contains(ReasonCode.MERCHANT_OUTAGE) ? "danger" : f.merchantLatencyP95Ms() > RuleBasedRiskPredictor.MERCHANT_SLOW_MS ? "warning" : "success"),
            f.providerTimeoutRate5m() == null ? new Signal("Recent provider timeout rate", "Unknown", "unknown")
                : f.providerTimeoutRate5m() >= RuleBasedRiskPredictor.PROVIDER_TIMEOUT_RATE ? new Signal("Recent provider timeout rate", "Elevated", "warning")
                : new Signal("Recent provider timeout rate", "Normal", "success"),
            f.clientRttP95Ms() > RuleBasedRiskPredictor.CLIENT_SLOW_MS || f.clientRequestErrorRate() >= RuleBasedRiskPredictor.CLIENT_ERROR_RATE
                ? new Signal("Observed client connection", "Unstable", "warning") : new Signal("Observed client connection", "Stable", "success"));
    }
}
```

```java
package com.payshield.risk;

import com.payshield.common.audit.*;
import com.payshield.common.error.*;
import com.payshield.payment.*;
import com.payshield.risk.telemetry.ClientProbe;
import com.payshield.riskmodel.*;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.*;
import org.slf4j.*;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

@Service
public class RiskService {
    private static final Logger log = LoggerFactory.getLogger(RiskService.class);
    public record Assessed(RiskAssessment assessment, List<RiskSignals.Signal> signals) {}
    private final TopupIntentRepository intents; private final HealthFeatureCollector collector; private final RiskPolicy policy;
    private final RiskModelConfig.LoadedModel model; private final RuleBasedRiskPredictor rules; private final RiskAssessmentRepository repo;
    private final RiskProperties props; private final AuditLog audit; private final JsonMapper json; private final Clock clock;
    private final Cooldowns rechecks;
    private final ExecutorService inference = Executors.newVirtualThreadPerTaskExecutor();

    RiskService(TopupIntentRepository intents, HealthFeatureCollector collector, RiskPolicy policy, RiskModelConfig.LoadedModel model,
                RuleBasedRiskPredictor rules, RiskAssessmentRepository repo, RiskProperties props, AuditLog audit, JsonMapper json, Clock clock) {
        this.intents = intents; this.collector = collector; this.policy = policy; this.model = model; this.rules = rules; this.repo = repo;
        this.props = props; this.audit = audit; this.json = json; this.clock = clock;
        this.rechecks = new Cooldowns(props.recheckCooldown(), ErrorCode.RECHECK_TOO_SOON);
    }

    public Assessed assess(UUID customerId, UUID intentId, ClientProbe client) {
        var intent = intents.findByIdAndCustomerId(intentId, customerId).orElseThrow(PayShieldException::notFound);
        var now = clock.instant();
        if (!intent.isPayable(now)) throw new PayShieldException(ErrorCode.INTENT_NOT_PAYABLE, "This top-up can no longer be paid.");
        rechecks.acquire(intentId, now);
        var collected = collector.collect(intent.getAmountPaise(), client, now);
        var d = policy.decide(collected, this::predictWithinBudget);
        var a = new RiskAssessment(UUID.randomUUID(), intentId, d.riskIndex(), d.level(), d.hardOutage(), d.reasons(), d.modelVersion(),
                                   d.telemetryComplete(), now, now.plus(props.assessmentTtl()), null);
        repo.insert(a, json.writeValueAsString(collected.raw()));
        audit.record("topup_intent", intentId, Actor.customer(customerId), "RISK_ASSESSED",
                     Map.of("level", a.level().name(), "model", a.modelVersion(), "hardOutage", a.hardOutage()));
        return new Assessed(a, RiskSignals.of(collected));
    }

    /** Model within the 250 ms budget, else the transparent rule baseline. Never a fabricated low score. */
    RiskPrediction predictWithinBudget(PaymentFeatures f) {
        if (model.model().isEmpty()) return rules.predict(f);
        try {
            return CompletableFuture.supplyAsync(() -> model.model().get().predict(f), inference)
                .get(props.inferenceBudget().toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException | ExecutionException e) {
            log.warn("model inference fallback cause={}", e.getClass().getSimpleName());
            return rules.predict(f);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return rules.predict(f);
        }
    }

    public Optional<RiskAssessment> latest(UUID intentId) { return repo.latest(intentId); }
    public void acknowledge(UUID assessmentId) { repo.acknowledge(assessmentId, clock.instant()); }
}
```

> `Cooldowns` moves from `com.payshield.payment` to `com.payshield.common.web` in this task, since it is now shared. Update the imports.

```java
package com.payshield.risk;

import com.payshield.identity.CustomerPrincipal;
import com.payshield.risk.telemetry.ClientProbe;
import com.payshield.riskmodel.ReasonCode;
import java.time.*;
import java.util.*;
import org.springframework.http.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
class RiskApiController {
    record RiskRequest(ClientProbe clientProbe) {}
    record Reason(String code, String label) {}
    record RiskView(UUID assessmentId, UUID intentId, Integer riskIndex, RiskLevel level, boolean hardOutage, List<Reason> reasons,
                    String recommendation, Gate gate, String modelVersion, boolean telemetryComplete, long expiresInSeconds,
                    List<RiskSignals.Signal> signals) {}
    private final RiskService risk; private final Clock clock;
    RiskApiController(RiskService risk, Clock clock) { this.risk = risk; this.clock = clock; }

    @PostMapping("/api/v1/topups/{id}/risk")
    ResponseEntity<RiskView> assess(@AuthenticationPrincipal CustomerPrincipal me, @PathVariable UUID id, @RequestBody(required = false) RiskRequest body) {
        var r = risk.assess(me.id(), id, body == null ? null : body.clientProbe());
        var a = r.assessment();
        return ResponseEntity.status(HttpStatus.CREATED).body(new RiskView(a.id(), a.intentId(), a.riskIndex(), a.level(), a.hardOutage(),
            a.reasons().stream().map(c -> new Reason(c.name(), c.label)).toList(), a.gate().recommendation, a.gate(), a.modelVersion(),
            a.telemetryComplete(), Math.max(0, Duration.between(clock.instant(), a.expiresAt()).toSeconds()), r.signals()));
    }
}
```

`RiskModelHealthIndicator implements HealthIndicator`: UP with the model version when it is loaded. Otherwise it reports `Health.status("DEGRADED").withDetail("fallback", "rules-v1")`, so the model's state is visible in `/actuator/health` (admin) without crashing the app.

Add to `application.yml`:

```yaml
payshield:
  topup: { intent-ttl: 15m, min-paise: 100, max-paise: 1000000 }
  risk:
    assessment-ttl: 30s
    telemetry-stale-after: 15s
    recheck-cooldown: 5s
    inference-budget: 250ms
    bands: { medium-from: 30, high-from: 60 }
    hard-outage: { consecutive-failures: 3, error-rate: 0.5, window: 60s }
    probe-interval: 5s
    model-location: classpath:models/risk-lr-v1/
  payment: { provider: simupi, confirmation-deadline: 60s, status-check-cooldown: 5s }
```

**Step 4: Write `RiskApiIT`**

It seeds `HealthWindows` as in Task 2.7 and covers:
- (a) healthy → 201, `level` LOW or MEDIUM, `expiresInSeconds` = 30, a `signals` array, and `modelVersion` = `risk-lr-v1`;
- (b) a second call within 5 s → 429 `RECHECK_TOO_SOON` with a `Retry-After` header;
- (c) no probes → `UNKNOWN`, `riskIndex` null, `recommendation` `RECHECK_BEFORE_PAYING`;
- (d) merchant consecutive failures → `gate` BLOCKED, `recommendation` `PAYMENT_UNAVAILABLE`;
- (e) another customer's intent → 404;
- (f) a `risk_assessments` row exists with `features_json` containing `merchantAgeMs`.

**Step 5: Run** → PASS. **Step 6: Commit** — `git add app/src && git commit -m "feat(risk): risk assessment API with graduated gates, 250ms model budget and rules fallback"`

### Task 2.9: Payment gate (expiry, acknowledgement, hard outage)

**Files:**
- Modify: `app/src/main/java/com/payshield/payment/PaymentOrchestrator.java` (replace the `assessmentId = null` line)
- Modify: `app/src/test/java/com/payshield/support/Fixtures.java` (add `assessment(intentId, level, hardOutage, createdAt)`)
- Modify: `app/src/test/java/com/payshield/payment/PaymentFlowIT.java` (insert a LOW assessment before each `pay`)
- Test: `app/src/test/java/com/payshield/payment/PaymentGateIT.java`

**Step 1: Add the fixture**

```java
    public UUID assessment(UUID intentId, String level, boolean hardOutage, java.time.Instant createdAt) {
        var id = UUID.randomUUID();
        jdbc.sql("""
            insert into risk_assessments(id,intent_id,features_json,score,level,hard_outage,reason_codes,model_version,telemetry_complete,created_at,expires_at)
            values (?,?,'{}'::jsonb,?,?,?,'', 'test',true,?,?)""")
            .params(id, intentId, "UNKNOWN".equals(level) ? null : 50, level, hardOutage,
                    java.sql.Timestamp.from(createdAt), java.sql.Timestamp.from(createdAt.plusSeconds(30))).update();
        return id;
    }
```

**Step 2: Write the failing IT**

```java
package com.payshield.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.payshield.support.*;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.*;

class PaymentGateIT extends IntegrationTestBase {
    @Autowired MockMvc mvc; @Autowired JdbcClient jdbc;
    Fixtures fx; UUID customer, wallet, intent;

    @BeforeEach void setUp() {
        fx = new Fixtures(jdbc); customer = fx.customer("CUSTOMER"); wallet = fx.wallet(customer, 0); intent = fx.intent(customer, wallet, 50_000, "OPEN");
        PROVIDER.stubFor(com.github.tomakehurst.wiremock.client.WireMock.post("/sim/v1/payments").willReturn(
            com.github.tomakehurst.wiremock.client.WireMock.aResponse().withStatus(201).withHeader("Content-Type", "application/json")
                .withBody("{\"providerReference\":\"SIM-GATE\",\"merchantReference\":\"x\",\"amountPaise\":50000,\"currency\":\"INR\",\"status\":\"PENDING\",\"recovery\":\"NONE\"}")));
    }
    ResultActions pay(boolean ack) throws Exception {
        return mvc.perform(post("/api/v1/topups/{id}/pay", intent).with(user(TestUsers.customer(customer))).with(csrf())
            .header("Idempotency-Key", UUID.randomUUID().toString()).contentType(MediaType.APPLICATION_JSON).content("{\"acknowledgeRisk\":" + ack + "}"));
    }

    @Test void requiresAssessment() throws Exception { pay(false).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("RISK_ASSESSMENT_REQUIRED")); }

    @Test void expiredAssessmentRejected() throws Exception {
        fx.assessment(intent, "LOW", false, clock.instant());
        clock.advance(Duration.ofSeconds(31));
        pay(false).andExpect(jsonPath("$.code").value("RISK_ASSESSMENT_EXPIRED"));
    }

    @Test void highNeedsAcknowledgementWhichIsAudited() throws Exception {
        UUID a = fx.assessment(intent, "HIGH", false, clock.instant());
        pay(false).andExpect(jsonPath("$.code").value("ACKNOWLEDGEMENT_REQUIRED"));
        pay(true).andExpect(status().isOk());
        assertThat(jdbc.sql("select acknowledged_at is not null from risk_assessments where id = ?").param(a).query(Boolean.class).single()).isTrue();
        assertThat(jdbc.sql("select count(*) from audit_events where action = 'RISK_ACKNOWLEDGED' and entity_id = ?").param(intent).query(Integer.class).single()).isEqualTo(1);
    }

    @Test void unknownBehavesLikeHigh() throws Exception {
        fx.assessment(intent, "UNKNOWN", false, clock.instant());
        pay(false).andExpect(jsonPath("$.code").value("ACKNOWLEDGEMENT_REQUIRED"));
    }

    @Test void hardOutageBlocksEvenWithAck() throws Exception {
        fx.assessment(intent, "HIGH", true, clock.instant());
        pay(true).andExpect(jsonPath("$.code").value("HARD_OUTAGE"));
        PROVIDER.verify(0, com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor(com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo("/sim/v1/payments")));
    }

    @Test void lowPaysWithoutAckAndLinksAssessment() throws Exception {
        UUID a = fx.assessment(intent, "LOW", false, clock.instant());
        pay(false).andExpect(status().isOk());
        assertThat(jdbc.sql("select risk_assessment_id from payment_attempts where intent_id = ?").param(intent).query(UUID.class).single()).isEqualTo(a);
    }
}
```

**Step 3: Run** → FAIL (`requiresAssessment` returns 200).

**Step 4: Implement the gate in `PaymentOrchestrator.prepare`**

```java
        var assessment = risk.latest(intentId)
            .orElseThrow(() -> new PayShieldException(ErrorCode.RISK_ASSESSMENT_REQUIRED, "Check payment health before paying."));
        if (assessment.expiredAt(now))
            throw new PayShieldException(ErrorCode.RISK_ASSESSMENT_EXPIRED, "The health check expired. Rechecking now.");
        if (assessment.gate() == Gate.BLOCKED || hardOutageNow.getAsBoolean())     // revalidate hard availability at pay time
            throw new PayShieldException(ErrorCode.HARD_OUTAGE, "Payments are temporarily unavailable. Please recheck shortly.");
        if (assessment.gate() == Gate.ACKNOWLEDGE_TO_CONTINUE) {
            if (!acknowledgeRisk) throw new PayShieldException(ErrorCode.ACKNOWLEDGEMENT_REQUIRED, "Confirm you understand the payment may be delayed.");
            risk.acknowledge(assessment.id());
            audit.record("topup_intent", intentId, Actor.customer(customerId), "RISK_ACKNOWLEDGED",
                         Map.of("assessmentId", assessment.id().toString(), "level", assessment.level().name()));
        }
        UUID assessmentId = assessment.id();
```

Here `hardOutageNow` is a `BooleanSupplier` bean in `RiskModelConfig`. It checks only `HealthWindows` consecutive failures against the configured threshold (cheap, no model). The check runs inside the locked transaction, which is fine because it makes no network call.

In `PaymentFlowIT`, call `fx.assessment(UUID.fromString(intent), "LOW", false, clock.instant())` after `createIntent`. Where a test advances the clock before a second `pay`, insert a fresh assessment.

**Step 5: Run** → PASS (`PaymentGateIT`, `PaymentFlowIT`). **Step 6: Commit** — `git add app/src && git commit -m "feat(payment): enforce risk gate (expiry, acknowledgement, hard outage) before initiation"`

### Task 2.10: Screen 2 — pre-payment health card

Apply `frontend-design`, `ui-ux-pro-max` and `modern-javascript-patterns`.

**Files:**
- Modify: `app/src/main/resources/templates/topup.html` (insert the risk section and `<template>`s inside the `canPay` card)
- Create: `app/src/main/resources/static/js/risk.js`
- Modify: `app/src/main/resources/static/js/topup.js` (pay sends `acknowledgeRisk`; auto-recheck on `RISK_ASSESSMENT_EXPIRED` / `ACKNOWLEDGEMENT_REQUIRED`)
- Test: `app/src/test/java/com/payshield/web/CustomerPagesIT.java` (add `topupPageContainsRiskCardShellAndTemplates`)

**Copy (exact strings; headline by level):**

| State | Headline | Sub-text |
|---|---|---|
| LOW | Conditions look favourable | This is not a guarantee of success. |
| MEDIUM | Some signals are degraded | You can pay; confirmation may take a little longer. |
| HIGH | Payment confirmation may be delayed | We recommend rechecking in a minute. |
| UNKNOWN | Health unknown | We can't assess conditions right now. Treat this like a high-risk payment. |
| BLOCKED | Payments are temporarily unavailable | Nothing has been charged. Recheck in a moment. |

**Step 1: Add the failing page test**

```java
    @Test void topupPageContainsRiskCardShellAndTemplates() throws Exception {
        UUID c = fx.customer("CUSTOMER"); UUID w = fx.wallet(c, 0); UUID i = fx.intent(c, w, 50_000, "OPEN");
        mvc.perform(get("/topups/{id}", i).with(user(TestUsers.customer(c))))
           .andExpect(content().string(containsString("data-testid=\"risk-card\"")))
           .andExpect(content().string(containsString("id=\"risk-ack\"")))
           .andExpect(content().string(containsString("Checking payment health")));
    }
```

**Step 2: Run** → FAIL.

**Step 3: Markup** (replace the `canPay` section of `topup.html`)

```html
  <section class="ps-card ps-risk" th:if="${topup.canPay}" id="risk-card" data-testid="risk-card" data-level="UNKNOWN" aria-labelledby="risk-headline" aria-live="polite">
    <div id="risk-loading">
      <p class="ps-eyebrow mb-2">Payment health</p>
      <p class="mb-2">Checking payment health…</p>
      <div class="ps-skeleton mb-2"></div><div class="ps-skeleton w-75"></div>
    </div>

    <div id="risk-result" hidden>
      <div class="ps-row mb-2">
        <p class="ps-eyebrow mb-0">Payment health</p>
        <span id="risk-pill" class="ps-pill"><i class="bi" aria-hidden="true"></i><span></span></span>
      </div>
      <h2 id="risk-headline" class="mb-1"></h2>
      <p id="risk-subtext" class="text-secondary mb-3"></p>

      <div id="risk-meter-block" class="mb-3">
        <div class="ps-row mb-1"><span class="small text-secondary">Risk index</span><span id="risk-index" class="ps-amount small"></span></div>
        <div class="ps-meter" role="meter" aria-valuemin="0" aria-valuemax="100" aria-labelledby="risk-headline"><span></span></div>
      </div>

      <ul id="risk-signals" class="ps-signal-list mb-3" aria-label="Signals"></ul>
      <ul id="risk-reasons" class="mb-3 small"></ul>

      <div id="risk-banner" class="ps-banner mb-3" hidden><i class="bi" aria-hidden="true"></i><p></p></div>

      <div class="form-check mb-3" id="risk-ack-row" hidden>
        <input class="form-check-input" type="checkbox" id="risk-ack">
        <label class="form-check-label" for="risk-ack">I understand confirmation may be delayed and I won't pay twice for this top-up.</label>
      </div>

      <div class="d-grid gap-2">
        <button type="button" class="btn btn-primary btn-lg" id="pay-button" data-testid="pay-button" hidden>
          <span class="spinner-border spinner-border-sm me-2" aria-hidden="true" hidden></span>
          <span data-label th:text="|Pay ${topup.amountFormatted}|">Pay ₹500.00</span></button>
        <button type="button" class="btn btn-outline-secondary btn-lg" id="recheck-button" data-testid="recheck-button">
          <span class="spinner-border spinner-border-sm me-2" aria-hidden="true" hidden></span><span data-label>Recheck</span></button>
      </div>
      <p class="ps-countdown mt-2 mb-0" id="risk-countdown"></p>
      <p class="small text-muted mt-1 mb-0">Model <span id="risk-model" class="ps-ref"></span> · Payment method: UPI (simulation)</p>
    </div>
  </section>

  <template id="signal-row"><li><span class="name"></span><span class="ps-pill"><span class="value"></span></span></li></template>
```

**Step 4: `static/js/risk.js`** (all DOM writes use `textContent`, never `innerHTML` with server data)

```js
import { api, ApiError } from './api.js';
import { busy } from './ui.js';

const COPY = {
  PAY:                     { level: 'LOW', headline: 'Conditions look favourable', sub: 'This is not a guarantee of success.', tone: 'success', icon: 'bi-shield-check', label: 'Low risk' },
  PAY_WITH_CAUTION:        { level: 'MEDIUM', headline: 'Some signals are degraded', sub: 'You can pay; confirmation may take a little longer.', tone: 'warning', icon: 'bi-exclamation-triangle', label: 'Medium risk' },
  ACKNOWLEDGE_TO_CONTINUE: { level: 'HIGH', headline: 'Payment confirmation may be delayed', sub: 'We recommend rechecking in a minute.', tone: 'danger', icon: 'bi-exclamation-octagon', label: 'High risk' },
  UNKNOWN:                 { level: 'UNKNOWN', headline: 'Health unknown', sub: "We can't assess conditions right now. Treat this like a high-risk payment.", tone: 'unknown', icon: 'bi-question-circle', label: 'Unknown' },
  BLOCKED:                 { level: 'HIGH', headline: 'Payments are temporarily unavailable', sub: 'Nothing has been charged. Recheck in a moment.', tone: 'danger', icon: 'bi-slash-circle', label: 'Unavailable' },
};

export async function measureClient(n = 3) {
  const samplesMs = []; let failures = 0;
  for (let i = 0; i < n; i++) {
    const t0 = performance.now();
    try {
      const res = await fetch('/api/v1/client-health/ping', { cache: 'no-store', credentials: 'same-origin', signal: AbortSignal.timeout(5000) });
      if (!res.ok) throw new Error();
      samplesMs.push(Math.round(performance.now() - t0));
    } catch { failures++; }
  }
  return { samplesMs, failures, attempts: n };
}

export function createRiskCard({ intentId, onState }) {
  const $ = (id) => document.getElementById(id);
  const card = $('risk-card'); if (!card) return null;
  let current = null, timer = null;

  function render(r) {
    current = r;
    const key = r.gate === 'BLOCKED' ? 'BLOCKED' : r.level === 'UNKNOWN' ? 'UNKNOWN' : r.gate;
    const c = COPY[key];
    card.dataset.level = c.level;
    const pill = $('risk-pill'); pill.className = `ps-pill ps-pill--${c.tone}`;
    pill.querySelector('.bi').className = `bi ${c.icon}`; pill.querySelector('span').textContent = c.label;
    $('risk-headline').textContent = c.headline; $('risk-subtext').textContent = c.sub;

    const meterBlock = $('risk-meter-block');
    meterBlock.hidden = r.riskIndex === null;
    if (r.riskIndex !== null) {
      $('risk-index').textContent = `${r.riskIndex}/100`;
      const meter = meterBlock.querySelector('[role="meter"]');
      meter.setAttribute('aria-valuenow', r.riskIndex);
      meter.style.setProperty('--ps-meter-value', r.riskIndex);    // CSSOM: allowed by CSP
    }
    const list = $('risk-signals'); list.replaceChildren();
    for (const s of r.signals) {
      const row = $('signal-row').content.cloneNode(true);
      row.querySelector('.name').textContent = s.name;
      row.querySelector('.value').textContent = s.value;
      row.querySelector('.ps-pill').classList.add(`ps-pill--${s.tone}`);
      list.append(row);
    }
    const reasons = $('risk-reasons'); reasons.replaceChildren(...r.reasons.map((x) => Object.assign(document.createElement('li'), { textContent: x.label })));

    const banner = $('risk-banner');
    banner.hidden = !(r.gate === 'BLOCKED' || r.gate === 'PAY_WITH_CAUTION');
    if (!banner.hidden) {
      banner.className = `ps-banner ps-banner--${r.gate === 'BLOCKED' ? 'danger' : 'warning'} mb-3`;
      banner.querySelector('.bi').className = `bi ${r.gate === 'BLOCKED' ? 'bi-slash-circle' : 'bi-exclamation-triangle'}`;
      banner.querySelector('p').textContent = r.gate === 'BLOCKED' ? 'Payment initiation is paused while a service is unavailable.' : 'Some health signals are degraded.';
    }

    const pay = $('pay-button'), ackRow = $('risk-ack-row'), ack = $('risk-ack'), recheck = $('recheck-button');
    ackRow.hidden = r.gate !== 'ACKNOWLEDGE_TO_CONTINUE'; ack.checked = false;
    pay.hidden = r.gate === 'BLOCKED';
    pay.disabled = r.gate === 'ACKNOWLEDGE_TO_CONTINUE';
    pay.querySelector('[data-label]').textContent = r.gate === 'ACKNOWLEDGE_TO_CONTINUE' ? 'Continue anyway' : pay.querySelector('[data-label]').textContent.replace('Continue anyway', 'Pay');
    pay.classList.toggle('btn-primary', r.gate !== 'ACKNOWLEDGE_TO_CONTINUE');
    pay.classList.toggle('btn-outline-secondary', r.gate === 'ACKNOWLEDGE_TO_CONTINUE');
    recheck.classList.toggle('btn-primary', r.gate === 'ACKNOWLEDGE_TO_CONTINUE' || r.gate === 'BLOCKED');
    recheck.classList.toggle('btn-outline-secondary', !(r.gate === 'ACKNOWLEDGE_TO_CONTINUE' || r.gate === 'BLOCKED'));
    $('risk-model').textContent = r.modelVersion;

    $('risk-loading').hidden = true; $('risk-result').hidden = false;
    startCountdown(r.expiresInSeconds);
    onState?.(r);
  }

  function startCountdown(seconds) {
    clearInterval(timer);
    const out = $('risk-countdown'); let left = seconds;
    const tick = () => {
      out.textContent = left > 0 ? `Valid for ${left}s` : 'Expired. Rechecking…';
      if (left-- <= 0) { clearInterval(timer); assess(); }
    };
    tick(); timer = setInterval(tick, 1000);
  }

  async function assess() {
    const btn = $('recheck-button'); busy(btn, true);
    try { render(await api(`/api/v1/topups/${intentId}/risk`, { method: 'POST', body: { clientProbe: await measureClient() } })); }
    catch (err) {
      if (err instanceof ApiError && err.code === 'RECHECK_TOO_SOON') setTimeout(assess, 5000);
      else { $('risk-loading').hidden = true; $('risk-result').hidden = false; $('risk-headline').textContent = 'Could not check payment health'; $('risk-subtext').textContent = err.message; }
    } finally { busy(btn, false); }
  }

  $('risk-ack')?.addEventListener('change', (e) => { $('pay-button').disabled = !e.target.checked; });
  $('recheck-button')?.addEventListener('click', assess);
  return { assess, current: () => current, acknowledged: () => $('risk-ack')?.checked === true };
}
```

Update `topup.js`: `const risk = createRiskCard({ intentId }); risk?.assess();`. The pay handler sends `{ acknowledgeRisk: risk.acknowledged() }`. On `ApiError` with code `RISK_ASSESSMENT_EXPIRED` or `ACKNOWLEDGEMENT_REQUIRED`, call `risk.assess()` and show the server's `detail`. On `HARD_OUTAGE`, re-assess.

**Step 4: Run** → PASS. Manually verify in a browser (the Task 2.11 checkpoint covers it).

**Step 5: Commit** — `git add app/src && git commit -m "feat(ui): Screen 2 payment health card with graduated consent and live expiry"`

### Task 2.11: Week-2 checkpoint — evaluation report and degraded-conditions demo

**Files:**
- Create: `ml-training/src/main/java/com/payshield/mltraining/Evaluation.java`
- Create: `docs/evaluation-results.md` (generated)

**Step 1: Implement `Evaluation.run(cfg, reportPath)`**

1. Generate the dataset and split it exactly as `train` does. Load the committed artifact through `TribuoRiskPredictor.load(app/src/main/resources/models/risk-lr-v1)`, so the evaluation exercises **the serving code path**.
2. Score the test split with (B) `RuleBasedRiskPredictor` and (C) Tribuo, reporting `Metrics.report` at the HIGH cut-off (`index ≥ 60`) **and** at `≥ 30`.
3. Report three slices separately: all, normal traffic (`!degraded`), fault traffic (`degraded`). Add **unseen combinations**: test examples whose set of active `EpisodeType`s never appears in train.
4. Add a threshold table for validation (cut-offs 10…90 step 5: precision, recall, warn rate), which is the input for re-tuning D3 bands.
5. Measure latency: 10,000 `predict` calls → p50/p95 in µs (single thread, after warm-up).
6. Write Markdown with a header stating the seed, dataset sizes, prevalence and the line: "Synthetic simulator data: establishes prototype behaviour, not real-world UPI accuracy."

**Step 2: Run it**

```powershell
.\mvnw.cmd -q -pl ml-training -am package '-DskipTests'
& $java21 -jar ml-training\target\ml-training-0.1.0-SNAPSHOT.jar evaluate --seed 42 --report docs\evaluation-results.md
```

Expected: the report exists. Check that PR-AUC(C) is greater than prevalence. Record whether it is ≥ PR-AUC(B); if it is not, **say so in the report** rather than tuning on test.

**Step 3: Decide the bands**

From the validation table, pick `high-from` and `medium-from`. If they differ from 30/60, update `application.yml` and D3 in `docs/decisions.md`, giving the validation precision/recall at each cut-off as the rationale.

**Step 4: Demo degraded conditions**

```powershell
. .\scripts\dev-env.ps1
Start-Process powershell -ArgumentList '-NoExit','-Command','. .\scripts\dev-env.ps1; .\mvnw.cmd -pl simulator spring-boot:run "-Dspring-boot.run.profiles=chaos"'
.\mvnw.cmd -pl app spring-boot:run '-Dspring-boot.run.profiles=demo'
# in a third shell, inject a merchant latency episode:
Invoke-RestMethod -Method Post http://localhost:8090/sim/admin/episodes -Headers @{ 'X-Sim-Admin-Token' = $env:SIM_ADMIN_TOKEN } `
  -ContentType 'application/json' -Body '{"type":"MERCHANT_LATENCY","duration":"PT10M","severity":0.9}'
```

Expected in the browser (screenshots in `docs/screens/week2/`):
- before the injection, the health card shows Low/Medium;
- within about 30 s after it, the card shows **High** with "Merchant service is responding slowly", Recheck is the primary button, and "Continue anyway" is disabled until the box is ticked;
- `DELETE /sim/admin/episodes` returns the card to normal on recheck.

Then stop the simulator: within 15 s the card shows **Health unknown** (stale telemetry), and after 3 failed probes it shows **Payments are temporarily unavailable**.

**Step 5: Full gate** — `.\mvnw.cmd clean verify` → `BUILD SUCCESS`.

**Step 6: Commit** — `git add ml-training docs && git commit -m "docs: week-2 evaluation report (rules vs Tribuo) and risk screen checkpoint"`

---

## Phase 3 — Week 3: webhook inbox, recovery, reconciliation, security, observability, Screens 3–4

**Week-3 deliverable (spec §21):** recovery when the debit happened but confirmation didn't, and duplicate prevention under retries and concurrency.

### Task 3.1: Webhook signature verifier (raw body, replay window, rotation)

**Files:**
- Create: `app/src/main/java/com/payshield/webhook/{WebhookSignatureVerifier.java,WebhookProperties.java}`
- Test: `app/src/test/java/com/payshield/webhook/WebhookSignatureVerifierTest.java`, `app/src/test/java/com/payshield/support/TestWebhooks.java`

**Step 1: Write the failing test** (it shares the vector with `simulator/.../WebhookSignerTest`)

```java
package com.payshield.webhook;

import static com.payshield.webhook.WebhookSignatureVerifier.Result.*;
import static org.assertj.core.api.Assertions.assertThat;

import com.payshield.support.TestWebhooks;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.List;
import org.junit.jupiter.api.Test;

class WebhookSignatureVerifierTest {
    static final byte[] BODY = "{\"eventId\":\"evt_test_1\",\"type\":\"payment.succeeded\"}".getBytes(StandardCharsets.UTF_8);
    static final String VECTOR = "t=1764230400,v1=ca9169e8d4c26c2b4de9066a39f38cf790f4a02b2de600f3e2fa739645bb6615";
    static final Instant NOW = Instant.ofEpochSecond(1764230400L + 10);
    final WebhookSignatureVerifier v = new WebhookSignatureVerifier(List.of("whsec_test_vector_0001"), Duration.ofSeconds(300));

    @Test void acceptsCrossModuleVector() { assertThat(v.verify(VECTOR, BODY, NOW)).isEqualTo(VALID); }
    @Test void rejectsTamperedBody() { assertThat(v.verify(VECTOR, "{\"eventId\":\"evt_test_2\"}".getBytes(StandardCharsets.UTF_8), NOW)).isEqualTo(SIGNATURE_MISMATCH); }
    @Test void rejectsReplayOutsideTolerance() { assertThat(v.verify(VECTOR, BODY, NOW.plusSeconds(301))).isEqualTo(STALE_TIMESTAMP); }
    @Test void rejectsFutureTimestampOutsideTolerance() { assertThat(v.verify(VECTOR, BODY, NOW.minusSeconds(400))).isEqualTo(STALE_TIMESTAMP); }
    @Test void malformedHeaders() {
        assertThat(v.verify(null, BODY, NOW)).isEqualTo(MALFORMED);
        assertThat(v.verify("garbage", BODY, NOW)).isEqualTo(MALFORMED);
        assertThat(v.verify("t=1764230400,v1=zz", BODY, NOW)).isEqualTo(MALFORMED);
        assertThat(v.verify("t=1764230400", BODY, NOW)).isEqualTo(MALFORMED);
    }
    @Test void rotationAcceptsNextSecret() {
        var rotating = new WebhookSignatureVerifier(List.of("whsec_old_old_old_old_old_old_old_old", "whsec_test_vector_0001"), Duration.ofSeconds(300));
        assertThat(rotating.verify(VECTOR, BODY, NOW)).isEqualTo(VALID);
    }
    @Test void anyOfMultipleV1Matches() {
        assertThat(v.verify("t=1764230400,v1=" + "00".repeat(32) + ",v1=" + VECTOR.substring(VECTOR.indexOf("v1=") + 3), BODY, NOW)).isEqualTo(VALID);
    }
    @Test void helperMatchesVector() { assertThat(TestWebhooks.sign("whsec_test_vector_0001", 1764230400L, BODY)).isEqualTo(VECTOR); }
}
```

`TestWebhooks.sign(secret, t, body)` is a test-only copy of the HMAC (same code as `WebhookSigner`). It lives in app tests so `app` never depends on `simulator`.

**Step 2: Run** → FAIL.

**Step 3: Implement**

```java
package com.payshield.webhook;

import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.*;
import java.util.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Verifies `t=<unix>,v1=<hex>` where v1 = HMAC_SHA256(secret, t + "." + rawBody). Constant-time compare; any configured secret. */
public final class WebhookSignatureVerifier {
    public enum Result { VALID, MALFORMED, STALE_TIMESTAMP, SIGNATURE_MISMATCH }
    private final List<byte[]> secrets; private final Duration tolerance;

    public WebhookSignatureVerifier(List<String> secrets, Duration tolerance) {
        this.secrets = secrets.stream().filter(s -> s != null && !s.isBlank()).map(s -> s.getBytes(StandardCharsets.UTF_8)).toList();
        if (this.secrets.isEmpty()) throw new IllegalStateException("at least one webhook secret is required");
        this.tolerance = tolerance;
    }

    public Result verify(String header, byte[] rawBody, Instant now) {
        if (header == null || header.length() > 1024) return Result.MALFORMED;
        Long t = null; var sigs = new ArrayList<byte[]>();
        for (String part : header.split(",")) {
            String[] kv = part.trim().split("=", 2);
            if (kv.length != 2) return Result.MALFORMED;
            try {
                switch (kv[0]) {
                    case "t" -> t = Long.parseLong(kv[1]);
                    case "v1" -> sigs.add(HexFormat.of().parseHex(kv[1]));
                    default -> { }                                      // forward-compatible: ignore unknown schemes
                }
            } catch (IllegalArgumentException e) { return Result.MALFORMED; }
        }
        if (t == null || sigs.isEmpty()) return Result.MALFORMED;
        if (Math.abs(now.getEpochSecond() - t) > tolerance.toSeconds()) return Result.STALE_TIMESTAMP;
        for (byte[] secret : secrets) {
            byte[] expected = hmac(secret, t, rawBody);
            for (byte[] sig : sigs) if (MessageDigest.isEqual(expected, sig)) return Result.VALID;
        }
        return Result.SIGNATURE_MISMATCH;
    }

    private static byte[] hmac(byte[] secret, long t, byte[] body) {
        try {
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            mac.update((t + ".").getBytes(StandardCharsets.US_ASCII));
            return mac.doFinal(body);
        } catch (GeneralSecurityException e) { throw new IllegalStateException(e); }
    }
}
```

```java
package com.payshield.webhook;

import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("payshield.webhook")
public record WebhookProperties(List<String> secrets, Duration tolerance, int maxBodyBytes) {
    public WebhookProperties {
        secrets = secrets == null ? List.of() : secrets.stream().filter(s -> s != null && !s.isBlank()).toList();
        if (secrets.isEmpty() || secrets.stream().anyMatch(s -> s.length() < 32))
            throw new IllegalStateException("PAYSHIELD_WEBHOOK_SECRET must be set (>= 32 chars)");
        if (tolerance == null) tolerance = Duration.ofSeconds(300);
        if (maxBodyBytes <= 0) maxBodyBytes = 65_536;
    }
}
```

Add `payshield.webhook: { secrets: "${PAYSHIELD_WEBHOOK_SECRET:},${PAYSHIELD_WEBHOOK_SECRET_NEXT:}", tolerance: 300s, max-body-bytes: 65536 }` to `application.yml`.

**Step 4: Run** → PASS (9). **Step 5: Commit** — `git add app/src && git commit -m "feat(webhook): raw-body HMAC verifier with replay window, rotation and shared test vector"`

### Task 3.2: Durable webhook inbox and processing

**Files:**
- Create: `app/src/main/java/com/payshield/webhook/{ProviderWebhook.java,ProviderEventStore.java,WebhookRejections.java,WebhookInbox.java,WebhookController.java,WebhookConfig.java}`
- Modify: `app/src/main/java/com/payshield/payment/PaymentSettlement.java` (adds the recovery hook in Task 3.4; here it stays status-only)
- Test: `app/src/test/java/com/payshield/webhook/WebhookIT.java`

**Step 1: Write the failing IT**

```java
package com.payshield.webhook;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.payshield.support.*;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.*;

class WebhookIT extends IntegrationTestBase {
    static final String SECRET = "whsec_test_primary_00000000000000000";
    @Autowired MockMvc mvc; @Autowired JdbcClient jdbc;
    Fixtures fx; Fixtures.Graph g; String ref;

    @BeforeEach void setUp() {
        fx = new Fixtures(jdbc);
        var c = fx.customer("CUSTOMER"); var w = fx.wallet(c, 0); var i = fx.intent(c, w, 50_000, "PAYING");
        var a = fx.attempt(i, w, 50_000, "PENDING", "NOT_CREDITED");
        g = new Fixtures.Graph(c, w, i, a);
        ref = jdbc.sql("select provider_reference from payment_attempts where id = ?").param(a).query(String.class).single();
    }

    String event(String eventId, String type, String status, long amount, String recovery) {
        return """
            {"eventId":"%s","type":"%s","occurredAt":"%s","data":{"providerReference":"%s","merchantReference":"%s","amountPaise":%d,"currency":"INR","status":"%s","recovery":"%s"}}"""
            .formatted(eventId, type, Instant.now(), ref, g.attemptId(), amount, status, recovery);
    }
    ResultActions deliver(String body, String secret, long t) throws Exception {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        return mvc.perform(post("/api/v1/webhooks/simupi").contentType(MediaType.APPLICATION_JSON).content(bytes)
            .header("PayShield-Signature", TestWebhooks.sign(secret, t, bytes)));           // NOTE: no session, no CSRF token
    }
    ResultActions deliver(String body) throws Exception { return deliver(body, SECRET, clock.instant().getEpochSecond()); }
    int count(String sql, Object... args) { return jdbc.sql(sql).params(args).query(Integer.class).single(); }

    @Test void signedSuccessCreditsOnceWithoutCsrf() throws Exception {
        deliver(event("evt_ok_1", "payment.succeeded", "SUCCEEDED", 50_000, "NONE")).andExpect(status().isOk());
        assertThat(fx.entries(g.attemptId(), "CREDIT")).isEqualTo(1);
        assertThat(count("select count(*) from provider_events where event_id = 'evt_ok_1' and processing_status = 'PROCESSED'")).isEqualTo(1);
    }

    @Test void concurrentDuplicateDeliveriesCreditOnce() throws Exception {
        String body = event("evt_dup_1", "payment.succeeded", "SUCCEEDED", 50_000, "NONE");
        var start = new CountDownLatch(1);
        List<Future<Integer>> codes = new ArrayList<>();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 6; i++) codes.add(pool.submit(() -> { start.await(); return deliver(body).andReturn().getResponse().getStatus(); }));
            start.countDown();
        }
        for (var c : codes) assertThat(c.get()).isEqualTo(200);
        assertThat(fx.entries(g.attemptId(), "CREDIT")).isEqualTo(1);
        assertThat(count("select count(*) from provider_events where event_id = 'evt_dup_1'")).isEqualTo(1);
    }

    @Test void badSignatureIs401AndNeverTouchesInbox() throws Exception {
        deliver(event("evt_bad_1", "payment.succeeded", "SUCCEEDED", 50_000, "NONE"), "whsec_wrong_wrong_wrong_wrong_wrong_00", clock.instant().getEpochSecond())
            .andExpect(status().isUnauthorized());
        assertThat(count("select count(*) from provider_events where event_id = 'evt_bad_1'")).isZero();
        assertThat(count("select count(*) from webhook_rejections where reason = 'SIGNATURE_MISMATCH'")).isPositive();
        assertThat(fx.balance(g.walletId())).isZero();
    }

    @Test void replayedOldSignatureIs401() throws Exception {
        deliver(event("evt_old_1", "payment.succeeded", "SUCCEEDED", 50_000, "NONE"), SECRET, clock.instant().getEpochSecond() - 301)
            .andExpect(status().isUnauthorized());
    }

    @Test void amountMismatchIsQuarantinedAndEscalated() throws Exception {
        deliver(event("evt_mis_1", "payment.succeeded", "SUCCEEDED", 50_100, "NONE")).andExpect(status().isOk());
        assertThat(jdbc.sql("select processing_status from provider_events where event_id = 'evt_mis_1'").query(String.class).single()).isEqualTo("QUARANTINED");
        assertThat(jdbc.sql("select recovery_status from payment_attempts where id = ?").param(g.attemptId()).query(String.class).single()).isEqualTo("ESCALATED");
        assertThat(fx.balance(g.walletId())).isZero();
    }

    @Test void outOfOrderPendingCannotDowngradeSuccess() throws Exception {
        deliver(event("evt_s_1", "payment.succeeded", "SUCCEEDED", 50_000, "NONE"));
        deliver(event("evt_p_1", "payment.pending", "PENDING", 50_000, "NONE")).andExpect(status().isOk());
        assertThat(jdbc.sql("select provider_status from payment_attempts where id = ?").param(g.attemptId()).query(String.class).single()).isEqualTo("SUCCEEDED");
        assertThat(jdbc.sql("select processing_status from provider_events where event_id = 'evt_p_1'").query(String.class).single()).isEqualTo("IGNORED");
    }

    @Test void contradictoryTerminalEscalatesWithoutFlipping() throws Exception {
        deliver(event("evt_s_2", "payment.succeeded", "SUCCEEDED", 50_000, "NONE"));
        deliver(event("evt_f_2", "payment.failed", "FAILED", 50_000, "NONE"));
        assertThat(jdbc.sql("select provider_status || '/' || recovery_status from payment_attempts where id = ?").param(g.attemptId()).query(String.class).single())
            .isEqualTo("SUCCEEDED/ESCALATED");
    }

    @Test void unknownMerchantReferenceQuarantinedWithoutFkError() throws Exception {
        String body = event("evt_unk_1", "payment.succeeded", "SUCCEEDED", 50_000, "NONE").replace(g.attemptId().toString(), UUID.randomUUID().toString());
        deliver(body).andExpect(status().isOk());
        assertThat(jdbc.sql("select processing_status from provider_events where event_id = 'evt_unk_1'").query(String.class).single()).isEqualTo("QUARANTINED");
    }

    @Test void unknownProviderIs404() throws Exception {
        mvc.perform(post("/api/v1/webhooks/othercorp").contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isNotFound());
    }
}
```

**Step 2: Run** → FAIL.

**Step 3: Implement**

```java
package com.payshield.webhook;

import java.time.Instant;

/** Provider DTO. Never leaks past the webhook package; converted to ProviderPaymentSnapshot. */
public record ProviderWebhook(String eventId, String type, Instant occurredAt, Data data) {
    public record Data(String providerReference, String merchantReference, Long amountPaise, String currency, String status, String recovery) {}
    public boolean wellFormed() {
        return eventId != null && eventId.matches("[A-Za-z0-9_-]{1,64}") && type != null && type.length() <= 32 && data != null
            && data.merchantReference() != null && data.providerReference() != null && data.amountPaise() != null
            && data.currency() != null && data.status() != null;
    }
}
```

```java
package com.payshield.webhook;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** provider_events: persisted BEFORE processing. (provider,event_id) unique = idempotent delivery. */
@Repository
public class ProviderEventStore {
    public enum Status { RECEIVED, PROCESSED, IGNORED, QUARANTINED, FAILED }
    public record Stored(UUID id, boolean inserted, Status status, String payloadHash) {}
    private final JdbcClient jdbc;
    ProviderEventStore(JdbcClient jdbc) { this.jdbc = jdbc; }

    public Stored insertIfAbsent(String provider, ProviderWebhook e, UUID attemptIdOrNull, String payloadHash, Instant now) {
        var inserted = jdbc.sql("""
            insert into provider_events(id,provider,event_id,attempt_id,event_type,occurred_at,received_at,payload_hash,processing_status)
            values (:id,:provider,:eventId,:attempt,:type,:occurred,:received,:hash,'RECEIVED')
            on conflict (provider, event_id) do nothing returning id""")
            .param("id", UUID.randomUUID()).param("provider", provider).param("eventId", e.eventId()).param("attempt", attemptIdOrNull)
            .param("type", e.type()).param("occurred", e.occurredAt() == null ? null : Timestamp.from(e.occurredAt()))
            .param("received", Timestamp.from(now)).param("hash", payloadHash).query(UUID.class).optional();
        if (inserted.isPresent()) return new Stored(inserted.get(), true, Status.RECEIVED, payloadHash);
        return jdbc.sql("select id, processing_status, payload_hash from provider_events where provider = ? and event_id = ?")
            .params(provider, e.eventId())
            .query((rs, i) -> new Stored(rs.getObject(1, UUID.class), false, Status.valueOf(rs.getString(2)), rs.getString(3))).single();
    }

    public void mark(UUID id, Status status, String note) {
        jdbc.sql("update provider_events set processing_status = ?, processing_note = ? where id = ?").params(status.name(), note, id).update();
    }

    public List<Map<String, Object>> forAttempt(UUID attemptId) {
        return jdbc.sql("select event_id, event_type, occurred_at, received_at, processing_status, processing_note from provider_events where attempt_id = ? order by received_at")
            .param(attemptId).query().listOfRows();
    }
}
```

```java
package com.payshield.webhook;

import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Unauthenticated deliveries: hash + reason only (never the body, never the signature). */
@Repository
class WebhookRejections {
    private final JdbcClient jdbc;
    WebhookRejections(JdbcClient jdbc) { this.jdbc = jdbc; }
    void record(String provider, String reason, String payloadHash) {
        jdbc.sql("insert into webhook_rejections(id,provider,reason,payload_hash) values (?,?,?,?)").params(UUID.randomUUID(), provider, reason, payloadHash).update();
    }
}
```

```java
package com.payshield.webhook;

import com.payshield.payment.*;
import com.payshield.payment.provider.*;
import com.payshield.payment.state.TransitionResult;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.util.*;
import org.slf4j.*;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

@Service
public class WebhookInbox {
    private static final Logger log = LoggerFactory.getLogger(WebhookInbox.class);
    public enum Outcome { ACCEPTED, DUPLICATE, UNAUTHENTICATED, MALFORMED, UNKNOWN_PROVIDER }
    private final WebhookSignatureVerifier verifier; private final ProviderEventStore events; private final WebhookRejections rejections;
    private final PaymentAttemptRepository attempts; private final PaymentSettlement settlement; private final JsonMapper json;
    private final MeterRegistry meters; private final Clock clock;

    WebhookInbox(WebhookSignatureVerifier verifier, ProviderEventStore events, WebhookRejections rejections, PaymentAttemptRepository attempts,
                 PaymentSettlement settlement, JsonMapper json, MeterRegistry meters, Clock clock) {
        this.verifier = verifier; this.events = events; this.rejections = rejections; this.attempts = attempts;
        this.settlement = settlement; this.json = json; this.meters = meters; this.clock = clock;
    }

    public Outcome receive(String provider, String signature, byte[] rawBody) {
        var outcome = receiveInternal(provider, signature, rawBody);
        meters.counter("payshield.webhook.received", "outcome", outcome.name()).increment();
        return outcome;
    }

    private Outcome receiveInternal(String provider, String signature, byte[] rawBody) {
        if (!"simupi".equals(provider)) return Outcome.UNKNOWN_PROVIDER;
        String hash = com.payshield.payment.IdempotencyKeys.sha256Bytes(rawBody);
        var verdict = verifier.verify(signature, rawBody, clock.instant());       // 1. authenticate the exact bytes
        if (verdict != WebhookSignatureVerifier.Result.VALID) { rejections.record(provider, verdict.name(), hash); return Outcome.UNAUTHENTICATED; }

        ProviderWebhook evt;                                                     // 2. parse only after authentication
        try { evt = json.readValue(rawBody, ProviderWebhook.class); } catch (JacksonException e) { rejections.record(provider, "UNPARSEABLE", hash); return Outcome.MALFORMED; }
        if (!evt.wellFormed()) { rejections.record(provider, "MALFORMED_FIELDS", hash); return Outcome.MALFORMED; }

        UUID attemptId = parseUuid(evt.data().merchantReference()).filter(attempts::existsById).orElse(null);
        var stored = events.insertIfAbsent(provider, evt, attemptId, hash, clock.instant());   // 3. persist before processing
        if (!stored.inserted()) {
            if (!stored.payloadHash().equals(hash)) { log.warn("webhook event id reused with different payload event={}", evt.eventId()); return Outcome.DUPLICATE; }
            if (stored.status() != ProviderEventStore.Status.RECEIVED && stored.status() != ProviderEventStore.Status.FAILED) return Outcome.DUPLICATE;
        }
        if (attemptId == null) { events.mark(stored.id(), ProviderEventStore.Status.QUARANTINED, "UNKNOWN_MERCHANT_REFERENCE"); return Outcome.ACCEPTED; }

        try {                                                                    // 4. process (idempotent; credit is exactly-once)
            var r = settlement.settle(attemptId, snapshot(evt), "WEBHOOK");
            var status = r.quarantined() ? ProviderEventStore.Status.QUARANTINED
                : r.transition() == TransitionResult.REJECTED_REGRESSION ? ProviderEventStore.Status.IGNORED : ProviderEventStore.Status.PROCESSED;
            events.mark(stored.id(), status, r.transition().name());
            return Outcome.ACCEPTED;
        } catch (RuntimeException e) {
            events.mark(stored.id(), ProviderEventStore.Status.FAILED, e.getClass().getSimpleName());
            throw e;                                                             // 500 → provider retries → FAILED row is reprocessed
        }
    }

    static ProviderPaymentSnapshot snapshot(ProviderWebhook e) {
        var d = e.data();
        return new ProviderPaymentSnapshot(d.providerReference(), d.merchantReference(), d.amountPaise(), d.currency(),
            SimUpiPaymentProvider.mapStatus(d.status()), d.recovery() == null ? RecoveryEvidence.NONE : RecoveryEvidence.valueOf(d.recovery()));
    }
    private static Optional<UUID> parseUuid(String s) { try { return Optional.of(UUID.fromString(s)); } catch (IllegalArgumentException e) { return Optional.empty(); } }
}
```

Add `public static String sha256Bytes(byte[] b)` to `IdempotencyKeys` and make `SimUpiPaymentProvider.mapStatus` public.

```java
package com.payshield.webhook;

import org.springframework.context.annotation.*;

@Configuration
class WebhookConfig {
    @Bean WebhookSignatureVerifier webhookSignatureVerifier(WebhookProperties props) { return new WebhookSignatureVerifier(props.secrets(), props.tolerance()); }
}
```

```java
package com.payshield.webhook;

import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

@RestController
class WebhookController {
    private final WebhookInbox inbox; private final WebhookProperties props;
    WebhookController(WebhookInbox inbox, WebhookProperties props) { this.inbox = inbox; this.props = props; }

    @PostMapping(path = "/api/v1/webhooks/{provider}", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Void> receive(@PathVariable String provider,
                                 @RequestHeader(name = "PayShield-Signature", required = false) String signature,
                                 @RequestHeader(name = HttpHeaders.CONTENT_LENGTH, required = false) Long length,
                                 @RequestBody byte[] rawBody) {                       // raw bytes: verified BEFORE any parsing
        if ((length != null && length > props.maxBodyBytes()) || rawBody.length > props.maxBodyBytes()) return ResponseEntity.status(HttpStatus.CONTENT_TOO_LARGE).build();
        return switch (inbox.receive(provider, signature, rawBody)) {
            case ACCEPTED, DUPLICATE -> ResponseEntity.ok().build();
            case UNAUTHENTICATED -> ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();   // same response for every auth failure
            case MALFORMED -> ResponseEntity.badRequest().build();
            case UNKNOWN_PROVIDER -> ResponseEntity.notFound().build();
        };
    }
}
```

**Step 4: Run** → PASS (9). **Step 5: Commit** — `git add app/src && git commit -m "feat(webhook): authenticated durable inbox with dedupe, quarantine and monotonic processing"`

### Task 3.3: Monotonic-state regression suite

Most behaviour already exists (Tasks 1.6, 1.11, 3.2). This task **locks it in** with a focused IT against `PaymentSettlement`, independent of HTTP.

**Files:**
- Test: `app/src/test/java/com/payshield/payment/MonotonicStateIT.java`

**Step 1: Write the IT**

Use `PaymentSettlement.settle` directly with snapshots. Each case asserts the final `(provider_status, wallet_status, recovery_status)` **and** the number of CREDIT entries:

| Sequence (applied in order) | Final provider/wallet/recovery | Credits |
|---|---|---|
| PENDING, SUCCEEDED | SUCCEEDED/CREDITED/NONE | 1 |
| SUCCEEDED, PENDING, UNKNOWN | SUCCEEDED/CREDITED/NONE | 1 |
| SUCCEEDED, SUCCEEDED, SUCCEEDED | SUCCEEDED/CREDITED/NONE | 1 |
| UNKNOWN, PENDING, FAILED | FAILED/NOT_CREDITED/NONE | 0 |
| FAILED, SUCCEEDED | FAILED/NOT_CREDITED/ESCALATED | 0 |
| SUCCEEDED, FAILED | SUCCEEDED/CREDITED/ESCALATED | 1 |

Also: `snapshotWithDifferentProviderReferenceIsQuarantined`, where an attempt bound to `SIM-A` receives a snapshot for `SIM-B` → escalated, no credit.

**Step 2: Run** → PASS (it should pass immediately; if it doesn't, fix the code, not the test). **Step 3: Commit** — `git commit -am "test: monotonic payment state regression matrix"`

### Task 3.4: Verified reversals and refunds with compensating ledger entries

**Files:**
- Create: `app/src/main/java/com/payshield/payment/RecoveryService.java`
- Modify: `app/src/main/java/com/payshield/payment/PaymentSettlement.java`
- Test: `app/src/test/java/com/payshield/payment/RecoveryIT.java`

**Step 1: Write the failing IT**

```java
package com.payshield.payment;

import static org.assertj.core.api.Assertions.assertThat;

import com.payshield.payment.provider.*;
import com.payshield.payment.state.ProviderStatus;
import com.payshield.support.*;
import com.payshield.wallet.WalletCreditService;
import java.util.UUID;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

class RecoveryIT extends IntegrationTestBase {
    @Autowired PaymentSettlement settlement; @Autowired WalletCreditService credit; @Autowired JdbcClient jdbc;
    Fixtures fx;
    @BeforeEach void setUp() { fx = new Fixtures(jdbc); }

    ProviderPaymentSnapshot snap(UUID attemptId, RecoveryEvidence r) {
        String ref = jdbc.sql("select provider_reference from payment_attempts where id = ?").param(attemptId).query(String.class).single();
        return new ProviderPaymentSnapshot(ref, attemptId.toString(), 50_000, "INR", ProviderStatus.SUCCEEDED, r);
    }
    String state(UUID a) { return jdbc.sql("select provider_status||'/'||wallet_status||'/'||recovery_status from payment_attempts where id = ?").param(a).query(String.class).single(); }

    @Test void reversalAfterCreditPostsCompensatingEntry() {
        var g = fx.succeededUncredited(50_000); credit.creditVerifiedAttempt(g.attemptId());
        settlement.settle(g.attemptId(), snap(g.attemptId(), RecoveryEvidence.REVERSED), "WEBHOOK");
        assertThat(fx.entries(g.attemptId(), "REVERSAL")).isEqualTo(1);
        assertThat(fx.balance(g.walletId())).isZero();
        assertThat(state(g.attemptId())).isEqualTo("SUCCEEDED/REVERSED/REVERSED");
    }

    @Test void reversalBeforeCreditNeverCredits() {
        var c = fx.customer("CUSTOMER"); var w = fx.wallet(c, 0); var i = fx.intent(c, w, 50_000, "PAYING");
        var a = fx.attempt(i, w, 50_000, "PENDING", "NOT_CREDITED");
        settlement.settle(a, snap(a, RecoveryEvidence.REVERSED), "LOOKUP");      // success + reversal in one lookup
        assertThat(fx.entries(a, "CREDIT")).isZero();
        assertThat(state(a)).isEqualTo("SUCCEEDED/NOT_CREDITED/REVERSED");
    }

    @Test void refundPendingIsNotRefunded() {
        var g = fx.succeededUncredited(50_000); credit.creditVerifiedAttempt(g.attemptId());
        settlement.settle(g.attemptId(), snap(g.attemptId(), RecoveryEvidence.REFUND_PENDING), "WEBHOOK");
        assertThat(state(g.attemptId())).isEqualTo("SUCCEEDED/CREDITED/REFUND_PENDING");
        assertThat(fx.entries(g.attemptId(), "REVERSAL")).isZero();
        settlement.settle(g.attemptId(), snap(g.attemptId(), RecoveryEvidence.REFUNDED), "WEBHOOK");
        assertThat(state(g.attemptId())).isEqualTo("SUCCEEDED/REVERSED/REFUNDED");
        assertThat(fx.balance(g.walletId())).isZero();
    }

    @Test void duplicateReversalEvidenceIsIdempotent() {
        var g = fx.succeededUncredited(50_000); credit.creditVerifiedAttempt(g.attemptId());
        settlement.settle(g.attemptId(), snap(g.attemptId(), RecoveryEvidence.REVERSED), "WEBHOOK");
        settlement.settle(g.attemptId(), snap(g.attemptId(), RecoveryEvidence.REVERSED), "LOOKUP");
        assertThat(fx.entries(g.attemptId(), "REVERSAL")).isEqualTo(1);
    }

    @Test void reversalExceedingBalanceEscalatesWithoutNegativeBalance() {
        var g = fx.succeededUncredited(50_000); credit.creditVerifiedAttempt(g.attemptId());
        jdbc.sql("update wallets set balance_paise = 10000 where id = ?").param(g.walletId()).update();   // money spent elsewhere
        settlement.settle(g.attemptId(), snap(g.attemptId(), RecoveryEvidence.REVERSED), "WEBHOOK");
        assertThat(fx.entries(g.attemptId(), "REVERSAL")).isZero();
        assertThat(state(g.attemptId())).isEqualTo("SUCCEEDED/CREDITED/ESCALATED");
    }
}
```

**Step 2: Run** → FAIL.

**Step 3: Implement**

```java
package com.payshield.payment;

import com.payshield.common.audit.*;
import com.payshield.payment.provider.RecoveryEvidence;
import com.payshield.payment.state.*;
import com.payshield.wallet.*;
import java.time.Clock;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** "Money returned" is only ever recorded from verified provider evidence, with a compensating ledger entry if credited. */
@Service
public class RecoveryService {
    private final PaymentLocks locks; private final WalletRepository wallets; private final WalletEntryRepository entries;
    private final AuditLog audit; private final Clock clock;
    RecoveryService(PaymentLocks locks, WalletRepository wallets, WalletEntryRepository entries, AuditLog audit, Clock clock) {
        this.locks = locks; this.wallets = wallets; this.entries = entries; this.audit = audit; this.clock = clock;
    }

    @Transactional
    public void apply(UUID attemptId, RecoveryEvidence evidence, String source) {
        if (evidence == RecoveryEvidence.NONE) return;
        var a = locks.lockAttempt(attemptId).attempt();                    // intent → attempt
        var now = clock.instant();
        var target = switch (evidence) {
            case REVERSED -> RecoveryStatus.REVERSED; case REFUND_PENDING -> RecoveryStatus.REFUND_PENDING;
            case REFUNDED -> RecoveryStatus.REFUNDED; case NONE -> throw new IllegalStateException();
        };
        if (!advances(a.getRecoveryStatus(), target)) {
            audit.record("payment_attempt", attemptId, Actor.provider(a.getProvider()), "STALE_RECOVERY_IGNORED", Map.of("current", a.getRecoveryStatus().name(), "reported", target.name()));
            return;
        }
        if (target != RecoveryStatus.REFUND_PENDING && a.getWalletStatus() == WalletStatus.CREDITED) {
            var wallet = wallets.findByIdForUpdate(a.getWalletId()).orElseThrow();   // → wallet (last)
            try {
                long after = wallet.debit(a.getAmountPaise());
                entries.save(WalletEntry.reversal(wallet.getId(), attemptId, a.getAmountPaise(), after, now));
                a.markWalletReversed(now);
                audit.record("payment_attempt", attemptId, Actor.SYSTEM, "WALLET_REVERSED", Map.of("amountPaise", a.getAmountPaise(), "source", source));
            } catch (Wallet.InsufficientBalanceException e) {
                a.escalate(now); a.scheduleCheck(now);                         // case opener picks it up; human review
                audit.record("payment_attempt", attemptId, Actor.SYSTEM, "REVERSAL_EXCEEDS_BALANCE", Map.of("source", source));
                return;
            }
        }
        a.setRecovery(target, now);
        audit.record("payment_attempt", attemptId, Actor.provider(a.getProvider()), "RECOVERY_" + target.name(), Map.of("source", source));
    }

    static boolean advances(RecoveryStatus from, RecoveryStatus to) {
        if (from == RecoveryStatus.REFUNDED || from == RecoveryStatus.REVERSED) return false;
        return !(to == RecoveryStatus.REFUND_PENDING && from == RecoveryStatus.REFUND_PENDING);
    }
}
```

`PaymentSettlement.settle` becomes:

```java
    public PaymentStateService.ApplyResult settle(UUID attemptId, ProviderPaymentSnapshot snapshot, String source) {
        var result = state.applySnapshot(attemptId, snapshot, source);
        if (!result.quarantined() && snapshot.recovery() != RecoveryEvidence.NONE) recovery.apply(attemptId, snapshot.recovery(), source);  // before credit
        if (result.creditDue()) creditSafely(attemptId);    // credit service re-checks eligibility under lock (REVERSED/REFUNDED → NOT_ELIGIBLE)
        return result;
    }
```

**Step 4: Run** `RecoveryIT`, `WebhookIT`, `MonotonicStateIT` → PASS. **Step 5: Commit** — `git add app/src && git commit -m "feat(payment): verified reversal/refund handling with compensating ledger entries"`

### Task 3.5: Reconciliation — case opening, SKIP LOCKED leases, lock-free HTTP, backoff, escalation, intent expiry

**Files:**
- Create: `app/src/main/java/com/payshield/reconciliation/{ReconciliationProperties.java,ReconciliationCase.java,CaseStatus.java,ReconciliationCaseRepository.java,CaseOpener.java,CaseClaimer.java,ReconciliationService.java,ReconciliationJob.java,IntentExpiryJob.java}`
- Modify: `app/src/main/java/com/payshield/payment/PaymentAttempt.java` (`start` sets `nextCheckAt = now + 15s` so an attempt orphaned by a crash before initiation is always swept)
- Test: `app/src/test/java/com/payshield/reconciliation/ReconciliationIT.java`

**Step 1: Write the failing IT**

```java
package com.payshield.reconciliation;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.assertj.core.api.Assertions.*;

import com.payshield.support.*;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

class ReconciliationIT extends IntegrationTestBase {
    @Autowired ReconciliationJob job; @Autowired CaseClaimer claimer; @Autowired ReconciliationService service;
    @Autowired JdbcClient jdbc; @Autowired TransactionTemplate tx;
    Fixtures fx;
    @BeforeEach void setUp() { fx = new Fixtures(jdbc); }

    UUID dueAttempt(String providerStatus, String walletStatus) {
        var c = fx.customer("CUSTOMER"); var w = fx.wallet(c, 0); var i = fx.intent(c, w, 50_000, "PAYING");
        var a = fx.attempt(i, w, 50_000, providerStatus, walletStatus);
        jdbc.sql("update payment_attempts set next_check_at = ?, initiated_at = ? where id = ?")
            .params(Timestamp.from(clock.instant().minusSeconds(1)), Timestamp.from(clock.instant().minusSeconds(61)), a).update();
        return a;
    }
    void lookupReturns(UUID a, String status) {
        String ref = jdbc.sql("select provider_reference from payment_attempts where id = ?").param(a).query(String.class).single();
        PROVIDER.stubFor(get("/sim/v1/payments/" + a).willReturn(okJson("""
            {"providerReference":"%s","merchantReference":"%s","amountPaise":50000,"currency":"INR","status":"%s","recovery":"NONE"}""".formatted(ref, a, status))));
    }
    String caseStatus(UUID a) { return jdbc.sql("select status from reconciliation_cases where attempt_id = ? order by created_at desc limit 1").param(a).query(String.class).single(); }

    @Test void lostCallbackIsRecoveredByPolling() {
        var a = dueAttempt("PENDING", "NOT_CREDITED");
        lookupReturns(a, "SUCCEEDED");
        job.runOnce();
        assertThat(fx.entries(a, "CREDIT")).isEqualTo(1);
        assertThat(caseStatus(a)).isEqualTo("RESOLVED");
        job.runOnce();
        assertThat(fx.entries(a, "CREDIT")).isEqualTo(1);
    }

    @Test void creditExceptionIsRetriedWithoutProviderCall() {
        var a = dueAttempt("SUCCEEDED", "CREDIT_EXCEPTION");
        job.runOnce();
        assertThat(fx.entries(a, "CREDIT")).isEqualTo(1);
        PROVIDER.verify(0, getRequestedFor(urlEqualTo("/sim/v1/payments/" + a)));
    }

    @Test void concurrentWorkersClaimDisjointBatches() throws Exception {
        for (int i = 0; i < 20; i++) dueAttempt("PENDING", "NOT_CREDITED");
        job.openDueCases();
        var start = new CountDownLatch(1);
        Future<List<CaseClaimer.Claim>> a, b;
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            a = pool.submit(() -> { start.await(); return claimer.claim("worker-a", clock.instant(), 20); });
            b = pool.submit(() -> { start.await(); return claimer.claim("worker-b", clock.instant(), 20); });
            start.countDown();
        }
        var ids = new HashSet<UUID>();
        a.get().forEach(c -> assertThat(ids.add(c.caseId())).isTrue());
        b.get().forEach(c -> assertThat(ids.add(c.caseId())).as("claimed twice").isTrue());
        assertThat(ids).hasSizeGreaterThanOrEqualTo(20);
    }

    @Test void expiredLeaseIsReclaimedAndStaleOwnerCannotComplete() {
        var a = dueAttempt("PENDING", "NOT_CREDITED");
        job.openDueCases();
        var claimA = claimer.claim("worker-a", clock.instant(), 50).stream().filter(c -> c.attemptId().equals(a)).findFirst().orElseThrow();
        assertThat(claimer.claim("worker-b", clock.instant(), 50)).noneMatch(c -> c.caseId().equals(claimA.caseId()));
        clock.advance(Duration.ofSeconds(31));                                     // worker-a "crashed"
        var claimB = claimer.claim("worker-b", clock.instant(), 50).stream().filter(c -> c.caseId().equals(claimA.caseId())).findFirst();
        assertThat(claimB).isPresent();
        assertThat(service.complete(claimA.caseId(), "worker-a", com.payshield.payment.PaymentVerificationService.Outcome.NO_CHANGE)).isFalse();
    }

    @Test void noRowLockIsHeldDuringProviderCall() throws Exception {
        var a = dueAttempt("PENDING", "NOT_CREDITED");
        String ref = jdbc.sql("select provider_reference from payment_attempts where id = ?").param(a).query(String.class).single();
        PROVIDER.stubFor(get("/sim/v1/payments/" + a).willReturn(okJson("""
            {"providerReference":"%s","merchantReference":"%s","amountPaise":50000,"currency":"INR","status":"PENDING","recovery":"NONE"}""".formatted(ref, a)).withFixedDelay(1_500)));
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var running = pool.submit(job::runOnce);
            Thread.sleep(500);                                                        // job is now inside the HTTP call
            assertThatCode(() -> tx.executeWithoutResult(s -> {
                jdbc.sql("set local lock_timeout = '200ms'").update();
                jdbc.sql("select id from payment_attempts where id = ? for update").param(a).query(UUID.class).single();
                jdbc.sql("select id from reconciliation_cases where attempt_id = ? for update").param(a).query(UUID.class).list();
            })).doesNotThrowAnyException();
            running.get();
        }
    }

    @Test void unavailableProviderBacksOffThenEscalates() {
        var a = dueAttempt("UNKNOWN", "NOT_CREDITED");
        PROVIDER.stubFor(get("/sim/v1/payments/" + a).willReturn(serverError()));
        job.runOnce();
        var next1 = jdbc.sql("select next_check_at from reconciliation_cases where attempt_id = ?").param(a).query(Timestamp.class).single().toInstant();
        assertThat(Duration.between(clock.instant(), next1)).isEqualTo(Duration.ofSeconds(10));        // 5 s × 2^1 after first retry
        clock.advance(Duration.ofMinutes(31));
        job.runOnce();
        assertThat(caseStatus(a)).isEqualTo("ESCALATED");
        assertThat(jdbc.sql("select recovery_status from payment_attempts where id = ?").param(a).query(String.class).single()).isEqualTo("ESCALATED");
    }

    @Test void unpaidIntentExpiresAfterTtl() {
        var c = fx.customer("CUSTOMER"); var w = fx.wallet(c, 0); var i = fx.intent(c, w, 50_000, "OPEN");
        clock.advance(Duration.ofMinutes(16));
        job.expireIntents();
        assertThat(jdbc.sql("select status from topup_intents where id = ?").param(i).query(String.class).single()).isEqualTo("EXPIRED");
    }
}
```

**Step 2: Run** → FAIL.

**Step 3: Implement**

```java
package com.payshield.reconciliation;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("payshield.reconciliation")
public record ReconciliationProperties(boolean enabled, Duration interval, int batchSize, Duration lease,
                                       Duration backoffInitial, Duration backoffMax, Duration escalateAfter) {
    public ReconciliationProperties {
        if (interval == null) interval = Duration.ofSeconds(5);
        if (batchSize <= 0) batchSize = 20;
        if (lease == null) lease = Duration.ofSeconds(30);
        if (backoffInitial == null) backoffInitial = Duration.ofSeconds(5);
        if (backoffMax == null) backoffMax = Duration.ofMinutes(5);
        if (escalateAfter == null) escalateAfter = Duration.ofMinutes(30);
    }
    public Duration backoff(int retryCount) {
        long ms = backoffInitial.toMillis() << Math.min(retryCount, 20);
        return Duration.ofMillis(Math.min(ms, backoffMax.toMillis()));
    }
}
```

Bind `enabled` with a default of `true` in `application.yml` (`payshield.reconciliation.enabled: ${PAYSHIELD_RECONCILIATION_ENABLED:true}` plus the other keys from §0.3).

```java
package com.payshield.reconciliation;
public enum CaseStatus { OPEN, ESCALATED, RESOLVED }
```

```java
package com.payshield.reconciliation;

import jakarta.persistence.*;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "reconciliation_cases")
public class ReconciliationCase {
    @Id private UUID id;
    @Column(name = "attempt_id", nullable = false, updatable = false) private UUID attemptId;
    @Column(nullable = false) private String reason;
    @Enumerated(EnumType.STRING) @Column(nullable = false) private CaseStatus status;
    @Column(name = "retry_count", nullable = false) private int retryCount;
    @Column(name = "next_check_at", nullable = false) private Instant nextCheckAt;
    @Column(name = "lease_owner") private String leaseOwner;
    @Column(name = "lease_until") private Instant leaseUntil;
    @Column(name = "last_error") private String lastError;
    @Column(name = "created_at", nullable = false, updatable = false) private Instant createdAt;
    @Column(name = "updated_at", nullable = false) private Instant updatedAt;
    @Column(name = "resolved_at") private Instant resolvedAt;
    @Version private long version;
    protected ReconciliationCase() {}

    public boolean heldBy(String owner, Instant now) { return owner.equals(leaseOwner) && leaseUntil != null && leaseUntil.isAfter(now); }
    public void resolve(Instant now) { status = CaseStatus.RESOLVED; resolvedAt = now; release(now); }
    public void retryLater(Instant at, String error, Instant now) { retryCount++; nextCheckAt = at; lastError = error; release(now); }
    public void escalate(Instant now) { if (status == CaseStatus.OPEN) status = CaseStatus.ESCALATED; updatedAt = now; }
    public void recheckNow(Instant now) { nextCheckAt = now; leaseOwner = null; leaseUntil = null; updatedAt = now; }
    private void release(Instant now) { leaseOwner = null; leaseUntil = null; updatedAt = now; }

    public UUID getId() { return id; } public UUID getAttemptId() { return attemptId; } public String getReason() { return reason; }
    public CaseStatus getStatus() { return status; } public int getRetryCount() { return retryCount; } public Instant getNextCheckAt() { return nextCheckAt; }
    public Instant getCreatedAt() { return createdAt; } public String getLastError() { return lastError; } public Instant getResolvedAt() { return resolvedAt; }
}
```

```java
package com.payshield.reconciliation;

import jakarta.persistence.LockModeType;
import java.util.*;
import org.springframework.data.jpa.repository.*;

public interface ReconciliationCaseRepository extends JpaRepository<ReconciliationCase, UUID> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select c from ReconciliationCase c where c.id = :id")
    Optional<ReconciliationCase> findByIdForUpdate(UUID id);
    Optional<ReconciliationCase> findFirstByAttemptIdAndStatusNot(UUID attemptId, CaseStatus status);
}
```

```java
package com.payshield.reconciliation;

import java.sql.Timestamp;
import java.time.Instant;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Detects unresolved attempts whose check is due and opens at most one case each (partial unique index + ON CONFLICT). */
@Component
class CaseOpener {
    private final JdbcClient jdbc;
    CaseOpener(JdbcClient jdbc) { this.jdbc = jdbc; }

    int openDue(Instant now) {
        return jdbc.sql("""
            insert into reconciliation_cases(id, attempt_id, reason, status, next_check_at, created_at, updated_at)
            select gen_random_uuid(), a.id,
                   case when a.recovery_status = 'ESCALATED' then 'PROVIDER_DATA_CONFLICT'
                        when a.provider_status = 'SUCCEEDED' then 'CREDIT_PENDING'
                        when a.provider_status in ('UNKNOWN','NOT_STARTED') then 'INITIATION_UNKNOWN'
                        else 'CONFIRMATION_OVERDUE' end,
                   case when a.recovery_status = 'ESCALATED' then 'ESCALATED' else 'OPEN' end,
                   :now, :now, :now
            from payment_attempts a
            where a.next_check_at <= :now
              and (a.provider_status in ('NOT_STARTED','INITIATED','PENDING','UNKNOWN')
                   or (a.provider_status = 'SUCCEEDED' and a.wallet_status in ('NOT_CREDITED','CREDIT_EXCEPTION')
                       and a.recovery_status not in ('REFUNDED','REVERSED','REFUND_PENDING'))
                   or a.recovery_status = 'ESCALATED')
              and not exists (select 1 from reconciliation_cases c where c.attempt_id = a.id and c.status <> 'RESOLVED')
            on conflict do nothing""")
            .param("now", Timestamp.from(now)).update();
    }
}
```

```java
package com.payshield.reconciliation;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/** Short transaction: lease due cases with FOR UPDATE SKIP LOCKED. Row locks end at commit; the lease survives. */
@Component
public class CaseClaimer {
    public record Claim(UUID caseId, UUID attemptId) {}
    private final JdbcClient jdbc; private final TransactionTemplate tx; private final ReconciliationProperties props;
    CaseClaimer(JdbcClient jdbc, TransactionTemplate tx, ReconciliationProperties props) { this.jdbc = jdbc; this.tx = tx; this.props = props; }

    public List<Claim> claim(String owner, Instant now, int batch) {
        return tx.execute(s -> jdbc.sql("""
            update reconciliation_cases set lease_owner = :owner, lease_until = :until, updated_at = :now
            where id in (select id from reconciliation_cases
                         where status <> 'RESOLVED' and next_check_at <= :now and (lease_until is null or lease_until < :now)
                         order by next_check_at limit :batch
                         for update skip locked)
            returning id, attempt_id""")
            .param("owner", owner).param("until", Timestamp.from(now.plus(props.lease()))).param("now", Timestamp.from(now)).param("batch", batch)
            .query((rs, i) -> new Claim(rs.getObject("id", UUID.class), rs.getObject("attempt_id", UUID.class))).list());
    }
}
```

```java
package com.payshield.reconciliation;

import com.payshield.common.audit.*;
import com.payshield.payment.*;
import com.payshield.payment.state.*;
import java.time.*;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ReconciliationService {
    private final ReconciliationCaseRepository cases; private final PaymentLocks locks; private final ReconciliationProperties props;
    private final AuditLog audit; private final Clock clock;
    ReconciliationService(ReconciliationCaseRepository cases, PaymentLocks locks, ReconciliationProperties props, AuditLog audit, Clock clock) {
        this.cases = cases; this.locks = locks; this.props = props; this.audit = audit; this.clock = clock;
    }

    /** Persist the result of a provider check. Lock order: intent → attempt → case. Returns false if the lease was lost. */
    @Transactional
    public boolean complete(UUID caseId, String owner, PaymentVerificationService.Outcome outcome) {
        UUID attemptId = cases.findById(caseId).map(ReconciliationCase::getAttemptId).orElseThrow();
        var a = locks.lockAttempt(attemptId).attempt();
        var c = cases.findByIdForUpdate(caseId).orElseThrow();
        var now = clock.instant();
        if (c.getStatus() == CaseStatus.RESOLVED || !c.heldBy(owner, now)) return false;     // concurrency check after the network call
        if (resolved(a)) {
            c.resolve(now); a.scheduleCheck(null);
            if (a.getRecoveryStatus() == RecoveryStatus.RECONCILIATION_PENDING) a.setRecovery(RecoveryStatus.NONE, now);
            audit.record("reconciliation_case", caseId, Actor.SYSTEM, "CASE_RESOLVED", Map.of("attemptId", attemptId.toString()));
            return true;
        }
        c.retryLater(now.plus(props.backoff(c.getRetryCount() + 1)), outcome == PaymentVerificationService.Outcome.PROVIDER_UNAVAILABLE ? "PROVIDER_UNAVAILABLE" : null, now);
        if (c.getStatus() == CaseStatus.OPEN && Duration.between(c.getCreatedAt(), now).compareTo(props.escalateAfter()) >= 0) {
            c.escalate(now); a.escalate(now);
            audit.record("reconciliation_case", caseId, Actor.SYSTEM, "CASE_ESCALATED", Map.of("attemptId", attemptId.toString(), "retries", c.getRetryCount()));
        }
        return true;
    }

    static boolean resolved(PaymentAttempt a) {
        return a.getProviderStatus() == ProviderStatus.FAILED
            || (a.getProviderStatus() == ProviderStatus.SUCCEEDED && a.getWalletStatus() == WalletStatus.CREDITED && a.getRecoveryStatus() != RecoveryStatus.ESCALATED)
            || a.getRecoveryStatus() == RecoveryStatus.REVERSED || a.getRecoveryStatus() == RecoveryStatus.REFUNDED;
    }

    @Transactional
    public void adminRecheck(UUID caseId, UUID adminId) {
        UUID attemptId = cases.findById(caseId).map(ReconciliationCase::getAttemptId).orElseThrow(com.payshield.common.error.PayShieldException::notFound);
        locks.lockAttempt(attemptId);
        var c = cases.findByIdForUpdate(caseId).orElseThrow();
        c.recheckNow(clock.instant());
        audit.record("reconciliation_case", caseId, Actor.admin(adminId), "ADMIN_RECHECK_QUEUED", Map.of());
    }

    @Transactional
    public void adminEscalate(UUID caseId, UUID adminId, String note) {
        UUID attemptId = cases.findById(caseId).map(ReconciliationCase::getAttemptId).orElseThrow(com.payshield.common.error.PayShieldException::notFound);
        var a = locks.lockAttempt(attemptId).attempt();
        var c = cases.findByIdForUpdate(caseId).orElseThrow();
        var now = clock.instant(); c.escalate(now); a.escalate(now);
        audit.record("reconciliation_case", caseId, Actor.admin(adminId), "ADMIN_ESCALATED", Map.of("note", note == null ? "" : note.substring(0, Math.min(200, note.length()))));
    }
}
```

> `ReconciliationService.complete` resolves a credited attempt only if it is not `ESCALATED`. Mismatch/conflict cases stay escalated for a human. In `ReconciliationCase.retryLater` with backoff `retryCount + 1`, the first retry waits 10 s, matching the IT. `escalate` keeps polling at the backoff cap, since an escalated case keeps `next_check_at`.

```java
package com.payshield.reconciliation;

import com.payshield.payment.PaymentVerificationService;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.util.UUID;
import org.slf4j.*;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class ReconciliationJob {
    private static final Logger log = LoggerFactory.getLogger(ReconciliationJob.class);
    private final String owner = "recon-" + UUID.randomUUID();
    private final CaseOpener opener; private final CaseClaimer claimer; private final ReconciliationService service;
    private final PaymentVerificationService verification; private final IntentExpiryJob expiry; private final ReconciliationProperties props;
    private final MeterRegistry meters; private final Clock clock;

    ReconciliationJob(CaseOpener opener, CaseClaimer claimer, ReconciliationService service, PaymentVerificationService verification,
                      IntentExpiryJob expiry, ReconciliationProperties props, MeterRegistry meters, Clock clock) {
        this.opener = opener; this.claimer = claimer; this.service = service; this.verification = verification; this.expiry = expiry;
        this.props = props; this.meters = meters; this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${payshield.reconciliation.interval:5s}")
    void scheduled() { if (props.enabled()) runOnce(); expireIntents(); }

    public void runOnce() {
        openDueCases();
        for (var claim : claimer.claim(owner, clock.instant(), props.batchSize())) {      // locks released here
            try {
                var outcome = verification.verify(claim.attemptId());                     // HTTP with NO DB locks held
                boolean kept = service.complete(claim.caseId(), owner, outcome);          // re-lock + lease check
                meters.counter("payshield.reconciliation.checks", "outcome", kept ? outcome.name() : "LEASE_LOST").increment();
            } catch (RuntimeException e) {
                log.warn("reconciliation check failed case={} error={}", claim.caseId(), e.getClass().getSimpleName());
                meters.counter("payshield.reconciliation.checks", "outcome", "ERROR").increment();   // lease expires → retried
            }
        }
    }
    public void openDueCases() { opener.openDue(clock.instant()); }
    public void expireIntents() { expiry.expire(clock.instant()); }
}
```

```java
package com.payshield.reconciliation;

import java.sql.Timestamp;
import java.time.Instant;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Component
class IntentExpiryJob {
    private final JdbcClient jdbc;
    IntentExpiryJob(JdbcClient jdbc) { this.jdbc = jdbc; }
    int expire(Instant now) {
        return jdbc.sql("""
            update topup_intents i set status = 'EXPIRED', updated_at = :now
            where i.status = 'OPEN' and i.expires_at <= :now
              and not exists (select 1 from payment_attempts a where a.intent_id = i.id and a.provider_status <> 'FAILED')""")
            .param("now", Timestamp.from(now)).update();
    }
}
```

Also expose the open-case gauge: `meters.gauge("payshield.reconciliation.cases.open", ...)`, backed by a `select count(*) from reconciliation_cases where status <> 'RESOLVED'` cached for 10 s in `ReconciliationMetrics`.

**Step 4: Run** `ReconciliationIT` → PASS. Then run the whole suite: `.\mvnw.cmd -pl app -am verify` → `BUILD SUCCESS`.

**Step 5: Commit** — `git add app/src && git commit -m "feat(reconciliation): SKIP LOCKED leasing, lock-free provider checks, backoff, escalation, intent expiry"`

### Task 3.6: Security hardening checks

Apply `backend-security-coder` and `api-security-best-practices`.

**Files:**
- Modify: `app/src/main/resources/application.yml` (session cookie: `server.servlet.session.cookie.same-site: lax`, `http-only: true`; a `docker` profile sets `secure: true` when served over HTTPS)
- Create: `app/src/main/java/com/payshield/web/PageExceptionAdvice.java` if it was not created in Task 1.12
- Verify: `ApiExceptionHandler` is `@RestControllerAdvice(annotations = RestController.class)` + `@Order(HIGHEST_PRECEDENCE)` (set in Task 1.5), so HTML controllers never receive ProblemDetail JSON
- Test: `app/src/test/java/com/payshield/SecurityHardeningIT.java`

**Step 1: Write the IT** (it fails first on anything not yet enforced)

- **Ownership:** for another customer's intent, `GET /api/v1/topups/{id}`, `POST .../pay`, `POST .../status-check`, `POST .../risk` and `GET /topups/{id}` all return **404** with `code` `NOT_FOUND`.
- **CSRF:** `POST /api/v1/topups` with `.with(csrf().asHeader())` → 201; without it → 403. `POST /api/v1/webhooks/simupi` without CSRF → 401 (signature), **not** 403.
- **RBAC:** `/api/v1/admin/**` and `/admin/**` → 403 for CUSTOMER and 401/302 for anonymous. `/actuator/health` → 200 for anonymous and contains no `components`. `/actuator/metrics` → 403 for CUSTOMER and 200 for ADMIN.
- **No leakage:** malformed JSON on `POST /api/v1/topups` → 400 ProblemDetail whose body contains none of `Exception`, `org.`, `SQL`, `tools.jackson`. Unknown `/api/v1/nope` → 404 without a stack trace.
- **Headers:** `Content-Security-Policy`, `X-Content-Type-Options: nosniff`, `X-Frame-Options: DENY` and `Cache-Control: no-store` on authenticated API responses (Spring Security's defaults).
- **Session:** after login the `JSESSIONID` cookie is `HttpOnly` and `SameSite=Lax` (assert via `MockMvc` login with a real registered user created by `CustomerRegistration`).

**Step 2: Run** → fix any failures in config/code (not in tests). **Step 3: Commit** — `git add app/src && git commit -m "test(security): ownership, CSRF scope, RBAC, error hygiene and header checks"`

### Task 3.7: Observability — correlation IDs, metrics, log hygiene

Apply `observability-engineer`.

**Files:**
- Create: `app/src/main/java/com/payshield/common/web/{CorrelationIdFilter.java,CorrelationRestClientCustomizer.java}`
- Create: `simulator/src/main/java/com/payshield/simulator/config/CorrelationIdFilter.java` (same 30 lines; the simulator is a separate deployable)
- Modify: `SimUpiPaymentProvider` (wrap `initiate`/`lookup` in `Timer.Sample` → `payshield.provider.calls{op,outcome}`), `RiskService` (`payshield.risk.assessments{level,model}`, `payshield.risk.inference{predictor}`), `WalletCreditService` (`payshield.wallet.credits{outcome}`)
- Test: `app/src/test/java/com/payshield/ObservabilityIT.java`, `app/src/test/java/com/payshield/LogHygieneIT.java`

**Step 1: Implement the filter**

```java
package com.payshield.common.web;

import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.IOException;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class CorrelationIdFilter extends OncePerRequestFilter {
    public static final String HEADER = "X-Correlation-Id", MDC_KEY = "correlationId";
    private static final Pattern VALID = Pattern.compile("[A-Za-z0-9-]{8,64}");

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain) throws ServletException, IOException {
        String incoming = req.getHeader(HEADER);
        String cid = incoming != null && VALID.matcher(incoming).matches() ? incoming : UUID.randomUUID().toString();  // never trust arbitrary input into logs
        MDC.put(MDC_KEY, cid);
        res.setHeader(HEADER, cid);
        try { chain.doFilter(req, res); } finally { MDC.remove(MDC_KEY); }
    }
}
```

```java
package com.payshield.common.web;

import org.slf4j.MDC;
import org.springframework.boot.restclient.RestClientCustomizer;
import org.springframework.stereotype.Component;

/** Propagates the correlation id to the provider so both services' logs line up. */
@Component
class CorrelationRestClientCustomizer implements RestClientCustomizer {
    @Override public void customize(org.springframework.web.client.RestClient.Builder builder) {
        builder.requestInterceptor((req, body, exec) -> {
            String cid = MDC.get(CorrelationIdFilter.MDC_KEY);
            if (cid != null) req.getHeaders().set(CorrelationIdFilter.HEADER, cid);
            return exec.execute(req, body);
        });
    }
}
```

> If `RestClientCustomizer` is not in `org.springframework.boot.restclient` under Boot 4.1, find its package with `.\mvnw.cmd -pl app dependency:tree` and the IDE, then fix the import.

**Step 2: Write the ITs**

- `ObservabilityIT`:
  - a response without an incoming id gets a UUID `X-Correlation-Id`; a valid incoming id is echoed; an invalid one (`"<script>"`) is replaced;
  - after creating an intent with `X-Correlation-Id: test-cid-12345678`, `audit_events.correlation_id` equals it;
  - as admin, `GET /actuator/metrics/payshield.webhook.received` → 200 after one webhook.
- `LogHygieneIT` (`@ExtendWith(OutputCaptureExtension.class)`): register a user with password `Pw-For-Log-Test-123` and email `hygiene@payshield.test`, log in, create a top-up, deliver one signed and one bad-signature webhook. Then assert the captured output contains **none** of: the password, the email, `whsec_test_primary`, any `PayShield-Signature` value, `"amountPaise":` (body fragments), `Bearer `.

**Step 3: Run** → PASS (fix any logger that leaks). **Step 4: Commit** — `git add app simulator && git commit -m "feat(obs): correlation ids end-to-end, payment metrics, log hygiene guard"`

### Task 3.8: Screen 3 — unresolved payment status with customer timeline

**Files:**
- Create: `app/src/main/java/com/payshield/support/{CustomerTimeline.java,TimelineEntry.java}`
- Modify: `app/src/main/java/com/payshield/web/TopupPageController.java`, `templates/topup.html`
- Test: `app/src/test/java/com/payshield/support/CustomerTimelineIT.java`, update `CustomerPagesIT`

**Customer-safe timeline mapping** (any action not listed is **hidden** from customers):

| Audit action | Customer text |
|---|---|
| INTENT_CREATED | Top-up created |
| RISK_ASSESSED | Payment health checked |
| RISK_ACKNOWLEDGED | You chose to continue despite the warning |
| ATTEMPT_CREATED | Payment started |
| INITIATION_ACCEPTED | Payment request accepted by the provider |
| INITIATION_INDETERMINATE | No response from the provider yet. We're verifying |
| PROVIDER_STATUS_SUCCEEDED | Provider confirmed the payment |
| PROVIDER_STATUS_FAILED | Provider reported the payment failed |
| WALLET_CREDITED | Wallet credited |
| WALLET_CREDIT_FAILED | Wallet credit delayed; retrying automatically |
| WALLET_REVERSED | Wallet credit reversed |
| RECOVERY_REVERSED | Reversal confirmed by the provider |
| RECOVERY_REFUND_PENDING | Refund requested; awaiting provider confirmation |
| RECOVERY_REFUNDED | Refund confirmed by the provider |
| CASE_ESCALATED, ADMIN_ESCALATED | Escalated to our support team |

**Step 1: Write the failing IT**

`CustomerTimelineIT`: create an intent, then an attempt, then a credit via services. `CustomerTimeline.forIntent(customerId, intentId)` returns entries in time order whose texts are exactly `["Top-up created", "Payment started", ..., "Wallet credited"]`. It contains **no** `STALE_STATUS_IGNORED` / `PROVIDER_DATA_MISMATCH` entries, and another customer gets 404.

**Step 2: Implement**

`CustomerTimeline` queries `audit_events` where `(entity_type, entity_id)` is the intent, or any attempt of that intent, or any case of those attempts. It orders by `id` and maps each action through the table above, dropping unmapped actions. Each `TimelineEntry(Instant at, String text, String tone)` takes its tone from the action: success for credited/confirmed, danger for failed, pending otherwise.

Page additions (inside `topup.html`, shown when `!topup.canPay`):

```html
  <section class="ps-card" aria-labelledby="details-title" th:if="${topup.attempt != null}">
    <h2 id="details-title" class="ps-card-title">Details</h2>
    <dl class="ps-signal-list mb-0">
      <div class="ps-row"><dt class="text-secondary fw-normal">Amount</dt><dd class="ps-amount mb-0" th:text="${topup.amountFormatted}"></dd></div>
      <div class="ps-row"><dt class="text-secondary fw-normal">Provider status</dt><dd class="mb-0" th:text="${providerLabel}">Pending verification</dd></div>
      <div class="ps-row"><dt class="text-secondary fw-normal">Wallet credit</dt><dd class="mb-0" th:text="${walletLabel}">Not yet recorded</dd></div>
      <div class="ps-row"><dt class="text-secondary fw-normal">Support reference</dt><dd class="mb-0 ps-ref" th:text="${#strings.substring(topup.id.toString(), 0, 8).toUpperCase()}"></dd></div>
    </dl>
  </section>

  <section class="ps-card" aria-labelledby="timeline-title">
    <h2 id="timeline-title" class="ps-card-title">Timeline</h2>
    <ol class="ps-timeline mb-0">
      <li th:each="e : ${timeline}"><span th:text="${e.text}">Payment started</span><time th:text="${@fmt.dateTime(e.at)}"></time></li>
    </ol>
  </section>

  <section class="ps-card" th:if="${topup.view.name() == 'UNDER_REVIEW' or topup.view.name() == 'VERIFYING' or topup.view.name() == 'PAID_CREDIT_PENDING'}">
    <h2 class="ps-card-title">Need help?</h2>
    <p class="text-secondary">Share the support reference above with the food app's support team. Never share your UPI PIN or OTP; we will never ask for them.</p>
  </section>
```

Controller labels (customer copy, from verified facts only):
- `providerLabel`: SUCCEEDED → "Confirmed", FAILED → "Failed", PENDING → "Pending", otherwise "Pending verification".
- `walletLabel`: CREDITED → "Recorded", REVERSED → "Reversed", otherwise "Not yet recorded".

**Step 3: Run** → PASS. **Step 4: Commit** — `git add app/src && git commit -m "feat(ui): Screen 3 unresolved payment status with customer-safe timeline"`

### Task 3.9: Screen 4 — admin reconciliation console and evidence report

Apply `frontend-design` and `ui-ux-pro-max`. Admin actions are **recheck** and **escalate** only. **No "mark paid" action exists, by design** (spec §16).

**Files:**
- Create: `app/src/main/java/com/payshield/support/{AdminCaseQuery.java,CaseRow.java,CaseDetail.java,CaseReport.java,AdminReconciliationApiController.java}`
- Create: `app/src/main/java/com/payshield/web/AdminPageController.java` (and delete `AdminPlaceholderController`)
- Create: `templates/admin/reconciliation.html`, `templates/admin/case.html`, `static/js/admin.js`
- Test: `app/src/test/java/com/payshield/support/AdminReconciliationIT.java`

**Step 1: Write the failing IT**

- As ADMIN:
  - `GET /admin/reconciliation` → 200 and the HTML contains the case's provider reference and the amount `₹500.00`;
  - `?status=ESCALATED` filters correctly;
  - an empty filter shows the empty state "No cases match these filters".
- As ADMIN, `POST /api/v1/admin/reconciliation/{id}/recheck` (CSRF) → 202. Then `next_check_at <= now`, `lease_owner` is null, and the audit row has `actor = 'admin:<uuid>'`, action `ADMIN_RECHECK_QUEUED`.
- `POST .../escalate` with `{"note":"customer called"}` → 202. The case and attempt are ESCALATED.
- `GET /api/v1/admin/reconciliation/{id}/report` → 200, `Content-Disposition: attachment; filename="case-<id>.json"`, JSON with `facts.amountPaise`, `providerEvents[]` (no payload), `walletEntries[]` and `timeline[]`. The audit records `REPORT_EXPORTED`. The JSON contains **no email**.
- `POST /api/v1/admin/reconciliation/{id}/mark-paid` → 404 or 405.
- As CUSTOMER, every admin route → 403.

**Step 2: Implement**

- `AdminCaseQuery` (JdbcClient): one query joining `reconciliation_cases c` → `payment_attempts a` → `topup_intents i`, with filters `status` (OPEN|ESCALATED|RESOLVED|ALL, default OPEN+ESCALATED) and `reason`, ordered `c.next_check_at`, limit 50 with offset paging.
- `CaseRow(caseId, reference, amountPaise, amountFormatted, ageMinutes, providerStatus, walletStatus, recoveryStatus, retryCount, reason, status, nextAction, lastError)`.
  - `nextAction` is "Needs review" when ESCALATED, "Resolved" when RESOLVED, otherwise "Auto-check at HH:mm IST".
- `CaseDetail` adds the attempt/intent facts, `ProviderEventStore.forAttempt`, the ledger entries and the full **internal** audit timeline. Admins see every action, labelled raw.
- `CaseReport` = `CaseDetail` + `generatedAt` + `generatedBy` (admin id) + the note "Facts are as recorded by PayShield from verified provider evidence."

`templates/admin/reconciliation.html` (admin shell):
- A page header "Reconciliation", with counts as pills (Open · Escalated).
- A filter bar (`form method=get`: status select, reason select, Apply).
- A responsive table `.table.ps-table` with columns: Reference (mono + copy), Amount (right-aligned, tabular), Age, Provider, Wallet, Retries, Reason, Status pill, Next action, and a "View" link.
- Under 768 px, rows collapse into cards (`.d-md-none` list + `.d-none .d-md-block` table).
- An empty state, and "Previous/Next" paging links.

`templates/admin/case.html`:
- A two-column layout at ≥ 992 px: facts card plus actions on the left, timeline on the right.
- "Recheck now" (primary) and "Escalate" (outline-danger) each open a Bootstrap modal with a confirm button. Escalate has an optional note textarea, max 200 chars.
- `admin.js` POSTs via `api()`, shows a toast on success and reloads.
- A "Download evidence report" link points at the report endpoint.
- A provider events table and a ledger entries table.

**Step 3: Run** → PASS. **Step 4: Commit** — `git add app/src && git commit -m "feat(admin): Screen 4 reconciliation console, case timeline, recheck/escalate and evidence export"`

### Task 3.10: Week-3 checkpoint — live fault demo through the UI

**Step 1:** `.\mvnw.cmd clean verify` → `BUILD SUCCESS`.

**Step 2:** Run the simulator (default profile) and the app (`demo`) as in Task 1.13. Webhooks now reach `http://localhost:8080/api/v1/webhooks/simupi`. As the customer, top up each amount below, paying through the health card (acknowledge if HIGH). Watch only the page (no Check-status clicks except where noted). Screenshots go in `docs/screens/week3/`.

| Amount | Expected customer outcome | Expected within |
|---|---|---|
| ₹500.00 | Completed (webhook) | ~5 s |
| ₹500.01 | Pending → Completed (polling after the 60 s deadline) | ~70 s |
| ₹500.02 | Completed, ledger shows **one** CREDIT | ~5 s |
| ₹500.03 | Completed (stale pending ignored) | ~5 s |
| ₹500.04 | Pending → Completed | ~95 s |
| ₹500.05 | Verifying → Completed, **one** provider initiate (simulator log) | ~70 s |
| ₹500.06 | Verifying → Pending → Completed (safe re-initiation, same key) | ~30 s |
| ₹500.07 | Failed; Pay allowed again after a new health check | ~5 s |
| ₹500.08 | Completed → Reversed (wallet back to its prior balance) | ~25 s |
| ₹500.09 | Completed → Refunded | ~25 s |
| ₹500.10 | Under review; admin console shows PROVIDER_DATA_CONFLICT | ~5 s |
| ₹500.11 | Webhook rejected (401 in app log) → Completed via polling | ~70 s |

**Step 3:** As admin, open the ₹500.10 case and download the report. Check that it opens as JSON and contains no email.

**Step 4: Commit** — `git add docs && git commit -m "docs: week-3 fault demo checkpoint"`

---

## Phase 4 — Week 4: scenario coverage, packaging, benchmarks, docs, visual QA, hardening

### Task 4.1: §17 scenario matrix — close the gaps

**Files:**
- Create: `app/src/test/java/com/payshield/scenarios/{TimeoutAfterAcceptanceIT.java,ClientDisconnectAfterInitiationIT.java,HealthyThenSuddenFaultIT.java,WalletDbFailureIT.java}`
- Create: `app/src/test/java/com/payshield/support/FaultHooksTestConfiguration.java`
- Create: `app/src/test/java/com/payshield/risk/RiskModelFallbackTest.java`

Traceability (every §17 row must map to at least one green test):

| §17 scenario | Test(s) |
|---|---|
| Normal payment | `PaymentFlowIT.normalTopUpCreditsExactlyOnce`, `WebhookIT.signedSuccessCreditsOnceWithoutCsrf` |
| Degraded conditions before payment | `RiskApiIT`, `RiskPolicyTest`, `PaymentGateIT.highNeedsAcknowledgementWhichIsAudited` |
| Healthy conditions then sudden provider fault | **`HealthyThenSuddenFaultIT`** (LOW assessment → initiate 503 → UNKNOWN → recon resolves) |
| Client disconnect after initiation | **`ClientDisconnectAfterInitiationIT`** (pay; no further client calls; webhook arrives; GET later shows COMPLETED; 2nd `/pay` returns the same attempt, 1 initiate) |
| Provider success but callback lost | `ReconciliationIT.lostCallbackIsRecoveredByPolling` |
| Callback repeated concurrently | `WebhookIT.concurrentDuplicateDeliveriesCreditOnce` |
| Callback out of order | `WebhookIT.outOfOrderPendingCannotDowngradeSuccess`, `MonotonicStateIT` |
| Wallet DB failure after verified success | **`WalletDbFailureIT`** (`CreditFaultHook` throws once for `amount % 100 == 12` → CREDIT_EXCEPTION, view PAID_CREDIT_PENDING → `job.runOnce()` → CREDITED once) |
| Provider final failure | `PaymentFlowIT.rejectedInitiationAllowsANewAttempt`, `MonotonicStateIT` |
| Verified refund or reversal | `RecoveryIT` |
| Invalid signature or mismatched amount | `WebhookIT.badSignatureIs401...`, `WebhookIT.amountMismatchIsQuarantinedAndEscalated`, `PaymentFlowIT.lookupWithWrongAmount...` |
| Concurrent clicks on Pay | `PaymentFlowIT.concurrentPayClicksInitiateOnce` |
| Stale/unavailable risk model | `HealthFeatureCollectorIT.staleTelemetryIsReportedNotScored`, **`RiskModelFallbackTest`** (bad `model-location` → `LoadedModel.model()` empty → `RiskService.predictWithinBudget` returns `rules-v1`; a model that sleeps 1 s → rules within ~300 ms) |
| Worker restarts during reconciliation | `ReconciliationIT.expiredLeaseIsReclaimedAndStaleOwnerCannotComplete` |
| Timeout **after** provider acceptance (spec §17 note) | **`TimeoutAfterAcceptanceIT`** (WireMock initiate returns 201 after a 4 s delay → UNKNOWN; lookup SUCCEEDED → recon credits once; `verify(1, postRequestedFor(...))`) |

`FaultHooksTestConfiguration`: `@TestConfiguration` with `@Bean CreditFaultHook` that throws `IllegalStateException("simulated wallet DB failure")` the first time it sees each attempt with `amountPaise % 100 == 12`, tracked in a `ConcurrentHashMap.newKeySet()`. **Import it only in `WalletDbFailureIT`.** That gives this IT its own Spring context; document the one extra context in a comment.

For each new IT: write it → run (expect PASS if the earlier tasks are right; if it fails, use `systematic-debugging`, never weaken the assertion) → commit.

**Commit:** `git add app/src/test && git commit -m "test: complete spec §17 scenario coverage with traceability"`

### Task 4.2: Container images, full-stack Compose, fault-run harness, comparison D

Apply `docker-expert`.

**Files:**
- Create: `app/Dockerfile`, `simulator/Dockerfile`, `.dockerignore`
- Modify: `compose.yaml` (add `simulator` and `app` under profile `stack`)
- Create: `scripts/fault-run.ps1`
- Modify: `docs/evaluation-results.md` (section D)

**Step 1: `app/Dockerfile`** (`simulator/Dockerfile` is identical except for the jar name `simulator-0.1.0-SNAPSHOT-exec.jar` and port 8090)

```dockerfile
# Build jars on the host first: .\mvnw.cmd clean package '-DskipTests'
FROM eclipse-temurin:21-jre-alpine AS extract
WORKDIR /w
COPY target/app-0.1.0-SNAPSHOT.jar app.jar
RUN java -Djarmode=tools -jar app.jar extract --layers --launcher --destination extracted

FROM eclipse-temurin:21-jre-alpine
RUN addgroup -S payshield && adduser -S payshield -G payshield
WORKDIR /opt/app
COPY --from=extract /w/extracted/dependencies/ ./
COPY --from=extract /w/extracted/spring-boot-loader/ ./
COPY --from=extract /w/extracted/snapshot-dependencies/ ./
COPY --from=extract /w/extracted/application/ ./
USER payshield
EXPOSE 8080
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-Djava.security.egd=file:/dev/urandom", "org.springframework.boot.loader.launch.JarLauncher"]
```

`.dockerignore` (repo root and module dirs): `**/src`, `**/*.md`, `.git`, `.env`, `ml-training/out`.

**Step 2: Extend `compose.yaml`**

```yaml
  simulator:
    profiles: [stack]
    build: ./simulator
    environment:
      SIM_API_KEY: ${SIM_API_KEY:?}
      SIM_ADMIN_TOKEN: ${SIM_ADMIN_TOKEN:?}
      PAYSHIELD_WEBHOOK_SECRET: ${PAYSHIELD_WEBHOOK_SECRET:?}
      SIM_WEBHOOK_URL: http://app:8080/api/v1/webhooks/simupi
      SPRING_PROFILES_ACTIVE: ${SIM_PROFILES:-default}
    ports: ["127.0.0.1:8090:8090"]
    healthcheck:
      test: ["CMD-SHELL", "wget -qO- http://localhost:8090/actuator/health | grep -q UP"]
      interval: 5s
      retries: 20
  app:
    profiles: [stack]
    build: ./app
    depends_on:
      postgres: { condition: service_healthy }
      simulator: { condition: service_healthy }
    environment:
      POSTGRES_HOST: postgres
      POSTGRES_USER: ${POSTGRES_USER:-payshield}
      POSTGRES_PASSWORD: ${POSTGRES_PASSWORD:?}
      SIM_BASE_URL: http://simulator:8090
      SIM_API_KEY: ${SIM_API_KEY:?}
      PAYSHIELD_WEBHOOK_SECRET: ${PAYSHIELD_WEBHOOK_SECRET:?}
      PAYSHIELD_WEBHOOK_SECRET_NEXT: ${PAYSHIELD_WEBHOOK_SECRET_NEXT:-}
      PAYSHIELD_DEMO_CUSTOMER_PASSWORD: ${PAYSHIELD_DEMO_CUSTOMER_PASSWORD:?}
      PAYSHIELD_DEMO_ADMIN_PASSWORD: ${PAYSHIELD_DEMO_ADMIN_PASSWORD:?}
      PAYSHIELD_RECONCILIATION_ENABLED: ${PAYSHIELD_RECONCILIATION_ENABLED:-true}
      SPRING_PROFILES_ACTIVE: demo
    ports: ["127.0.0.1:8080:8080"]
    healthcheck:
      test: ["CMD-SHELL", "wget -qO- http://localhost:8080/actuator/health/readiness | grep -q UP"]
      interval: 5s
      retries: 30
```

**Step 3: Bring it up from scratch**

```powershell
.\mvnw.cmd clean package '-DskipTests'
docker compose --profile stack down -v
docker compose --profile stack up --build -d
docker compose --profile stack ps
Invoke-RestMethod http://localhost:8080/actuator/health
```

Expected: all three services are `healthy`; health returns `{"status":"UP"}`.

**Step 4: `scripts/fault-run.ps1`** (drives the real HTTP API like a browser; never calls `status-check`, so recovery is attributable to webhooks/reconciliation only)

```powershell
param(
  [string]$Base = 'http://localhost:8080',
  [string]$Mode = 'recon-on',
  [int]$WaitSeconds = 180
)
$ErrorActionPreference = 'Stop'
. "$PSScriptRoot\dev-env.ps1"
$s = New-Object Microsoft.PowerShell.Commands.WebRequestSession
$login = Invoke-WebRequest "$Base/login" -WebSession $s -UseBasicParsing
$csrf = ([regex]'name="_csrf" value="([^"]+)"').Match($login.Content).Groups[1].Value
Invoke-WebRequest "$Base/login" -Method Post -WebSession $s -UseBasicParsing -MaximumRedirection 5 `
  -Body @{ username = 'customer@payshield.test'; password = $env:PAYSHIELD_DEMO_CUSTOMER_PASSWORD; _csrf = $csrf } | Out-Null
$page = Invoke-WebRequest "$Base/wallet" -WebSession $s -UseBasicParsing
$token = ([regex]'name="_csrf" content="([^"]+)"').Match($page.Content).Groups[1].Value
$headerName = ([regex]'name="_csrf_header" content="([^"]+)"').Match($page.Content).Groups[1].Value

function Call($method, $path, $body) {
  $h = @{ $headerName = $token; 'Idempotency-Key' = [guid]::NewGuid().ToString() }
  $json = if ($body) { $body | ConvertTo-Json -Compress } else { $null }
  Invoke-RestMethod "$Base$path" -Method $method -WebSession $s -Headers $h -ContentType 'application/json' -Body $json
}

$expected = [ordered]@{ 50000='COMPLETED'; 50001='COMPLETED'; 50002='COMPLETED'; 50003='COMPLETED'; 50004='COMPLETED'; 50005='COMPLETED';
                        50006='COMPLETED'; 50007='FAILED'; 50008='REVERSED'; 50009='REFUNDED'; 50010='UNDER_REVIEW'; 50011='COMPLETED' }
$runs = foreach ($amount in $expected.Keys) {
  $intent = Call Post '/api/v1/topups' @{ amountPaise = [long]$amount; currency = 'INR' }
  Call Post "/api/v1/topups/$($intent.id)/risk" @{ clientProbe = @{ samplesMs = @(50, 60, 55); failures = 0; attempts = 3 } } | Out-Null
  $paid = Call Post "/api/v1/topups/$($intent.id)/pay" @{ acknowledgeRisk = $true }
  [pscustomobject]@{ amount = $amount; id = $intent.id; started = Get-Date; resolvedAt = $null; final = $paid.view }
}
$deadline = (Get-Date).AddSeconds($WaitSeconds)
while ((Get-Date) -lt $deadline -and ($runs | Where-Object { -not $_.resolvedAt })) {
  foreach ($r in $runs | Where-Object { -not $_.resolvedAt }) {
    $v = (Invoke-RestMethod "$Base/api/v1/topups/$($r.id)" -WebSession $s).view
    $r.final = $v
    if ($v -eq $expected["$($r.amount)"]) { $r.resolvedAt = Get-Date }
  }
  Start-Sleep -Seconds 3
}
$report = $runs | ForEach-Object { [pscustomobject]@{ amount = $_.amount; expected = $expected["$($_.amount)"]; final = $_.final
  ok = ($_.final -eq $expected["$($_.amount)"]); seconds = if ($_.resolvedAt) { [int]($_.resolvedAt - $_.started).TotalSeconds } else { $null } } }
New-Item -ItemType Directory -Force docs\eval | Out-Null
$report | ConvertTo-Json | Out-File -Encoding utf8 "docs\eval\fault-run-$Mode.json"
$report | Format-Table -AutoSize
if ($Mode -eq 'recon-on' -and ($report | Where-Object { -not $_.ok })) { exit 1 }
```

**Step 5: Comparison D** (reconciliation on vs off, same fault schedule)

```powershell
.\scripts\fault-run.ps1 -Mode recon-on                       # expected: every row ok, exit 0
$env:PAYSHIELD_RECONCILIATION_ENABLED = 'false'; docker compose --profile stack up -d app
.\scripts\fault-run.ps1 -Mode recon-off                      # expected: .01 .05 .06 .11 NOT resolved
Remove-Item Env:PAYSHIELD_RECONCILIATION_ENABLED; docker compose --profile stack up -d app
```

Write a section "D — Reconciliation enabled vs disabled" in `docs/evaluation-results.md`: a table per amount with the final state and time-to-correct-state in both modes, plus "injected mismatches detected within the window" (target ≥ 95 %, spec §18), duplicate credits (`select attempt_id, count(*) from wallet_entries where entry_type='CREDIT' group by 1 having count(*) > 1` → must be empty) and provider initiations per intent from the simulator log. Note that the simulator demo amounts give one sample per scenario. For p95 timing, loop the script 10 times (`-Mode recon-on-$i`) and aggregate.

**Step 6: Commit** — `git add app/Dockerfile simulator/Dockerfile .dockerignore compose.yaml scripts docs && git commit -m "build: container images, full-stack compose, fault-run harness and comparison D"`

### Task 4.3: Benchmarks A/B/C (§18)

**Files:**
- Create: `ml-training/src/main/java/com/payshield/mltraining/benchmark/Benchmark.java`
- Test: `ml-training/src/test/java/com/payshield/mltraining/benchmark/BenchmarkTest.java`

**Step 1: Write the failing test.** On a 6-day dataset, `Benchmark.compare(...)` returns rows A/B/C such that:
- A has `warned = 0`, `missed = positives`, `deferred = 0`;
- each row satisfies `deferred + completed == n`;
- **no row counts a deferred attempt as successful**: `successfulCompleted ≤ completed`.

**Step 2: Implement.** On the **test** split:
- **(A)** no warning;
- **(B)** `RuleBasedRiskPredictor`, HIGH = index ≥ `high-from`;
- **(C)** the committed `risk-lr-v1` via `TribuoRiskPredictor`, at the same cut-off **and** at a cut-off chosen **on validation** to match B's validation recall (comparison "at equal recall", §18).

For each, report: n, warned, deferred, completed, completed-and-confirmed-on-time, completed-but-delayed, missed incidents and false warnings, plus precision/recall/PR-AUC/Brier (C only for Brier). Use two explicit deferral assumptions, 100 % and 50 % of warned customers defer; deferral is decided by a seeded RNG, never by the label.

Write the section between `<!-- benchmark:start -->` and `<!-- benchmark:end -->` in `docs/evaluation-results.md`, replacing the old content. Include the disclaimer: "Deferred attempts are reported separately and are never counted as successful payments."

**Step 3: Run**

```powershell
.\mvnw.cmd -q -pl ml-training -am package '-DskipTests'
& $java21 -jar ml-training\target\ml-training-0.1.0-SNAPSHOT.jar benchmark --seed 42 --report docs\evaluation-results.md
```

**Step 4: Commit** — `git add ml-training docs && git commit -m "feat(ml): §18 A/B/C benchmark with explicit deferral accounting"`

### Task 4.4: OpenAPI documentation (admin-only)

Apply `api-documenter`.

**Files:**
- Modify: `app/pom.xml` (add `springdoc-openapi-starter-webmvc-ui`)
- Modify: `SecurityConfig.java` (a second, higher-priority `SecurityFilterChain` for `/v3/api-docs/**` and `/swagger-ui/**`: ADMIN only, and a CSP allowing `'unsafe-inline'` styles for Swagger UI **on these paths only**)
- Create: `app/src/main/java/com/payshield/config/OpenApiConfig.java` (title, version, description of `Idempotency-Key`, ProblemDetail error model, and the webhook signature scheme `PayShield-Signature: t=..,v1=..`. **No secrets, no example secret values.**)
- Test: `app/src/test/java/com/payshield/OpenApiIT.java`

**Step 1: Compatibility check first** — `.\mvnw.cmd -pl app -am verify '-Dtest=NONE' '-Dsurefire.failIfNoSpecifiedTests=false' '-Dit.test=PostgresSmokeIT'` with the dependency added. If the context fails to start, pick the springdoc release whose docs list Spring Boot 4.1 support, update `springdoc.version`, and record it in D1.

**Step 2: IT**
- ADMIN `GET /v3/api-docs` → 200 and contains `/api/v1/topups/{id}/pay`, `/api/v1/webhooks/{provider}` and `Idempotency-Key`;
- CUSTOMER → 403; anonymous → 401;
- the document contains neither `whsec_` nor `Bearer test`.

**Step 3: Annotate** controllers minimally (`@Tag`, `@Operation(summary=...)`, documented error responses with `ProblemDetail`).

**Step 4: Commit** — `git add app && git commit -m "docs(api): admin-only OpenAPI for the §14 REST API"`

### Task 4.5: Visual QA (desktop + mobile)

Apply `ui-visual-validator`, `ui-ux-pro-max` and the global `playwright-cli` skill, against the running `stack`.

**Step 1: Capture** each screen at **390×844** and **1440×900** into `docs/screens/final/{mobile,desktop}/`:
- login (plus the error state)
- wallet (empty, and with history)
- top-up: health card LOW / MEDIUM / HIGH with ack / UNKNOWN / BLOCKED
- status: VERIFYING / COMPLETED / FAILED / REVERSED / UNDER_REVIEW
- admin list (data and empty)
- case detail with the escalate modal open

To force states, inject chaos episodes or use magic amounts; to get UNKNOWN, stop the simulator.

**Step 2: Checklist** (each item has a pass/fail note in `docs/visual-qa.md`)
- [ ] No horizontal scroll at 390 px. Tables collapse to cards under 768 px.
- [ ] Every interactive element is ≥ 44×44 px and has a visible focus ring. The tab order follows the visual order. The skip link works.
- [ ] Text contrast matches the D5 verified pairs. No text on `--ps-divider`. Input borders use `--ps-border-input`.
- [ ] Every amount shows Indian grouping and tabular alignment. No raw paise appears in the UI.
- [ ] Status copy matches `CustomerView` messages exactly. "Paid", "Refunded" and "Reversed" appear only for verified states.
- [ ] UNKNOWN never looks like LOW (dashed treatment, neutral tone, "Health unknown").
- [ ] Loading skeletons, empty states and error banners exist on wallet, top-up and admin.
- [ ] `prefers-reduced-motion` disables shimmer and meter transitions.
- [ ] The browser console shows no CSP violations and no 404s for assets.

**Step 3:** Fix every failed item in templates/CSS/JS, rerun `CustomerPagesIT` and `AdminReconciliationIT`, and recapture.

**Step 4: Commit** — `git add app docs && git commit -m "fix(ui): visual QA pass across mobile and desktop"`

### Task 4.6: Threat model, production audit, README

Apply `threat-modeling-expert`, `production-code-audit`, `vibe-code-auditor`, `code-reviewer` and `codebase-audit-pre-push`.

**Step 1: `docs/threat-model.md`** (STRIDE over these trust boundaries: browser↔app, app↔simulator, simulator→webhook, app↔PostgreSQL, admin console). Each threat maps to the control and test that covers it, e.g. forged webhook → `WebhookSignatureVerifier` + `WebhookIT.badSignature...`. List the accepted MVP risks: single-instance in-memory cooldowns and telemetry, no login rate limiting, HTTP in local dev.

**Step 2: Mechanical audits** (each must produce **no** output)

```powershell
git grep -nE "\b(double|float)\b.*([Pp]aise|[Aa]mount|[Bb]alance)" -- app/src/main risk-model/src/main
git grep -nE "(password|secret|token|api[-_]?key)\s*[:=]\s*['\"][^'\"$\{]{8,}" -- ':!*.md' ':!**/test/**'
git ls-files .env
git grep -n "log\.\(info\|warn\|error\|debug\).*\(email\|password\|secret\|signature\|body\)" -- app/src/main simulator/src/main
git grep -n "now()" -- app/src/main/java
```

The last command may only show SQL `DEFAULT now()` in migrations (which live outside `java`). Any hit in Java SQL strings is a Clock-rule violation: fix it.

**Step 3: Review pass.** Run the `code-reviewer` skill over the branch diff. Fix every critical or high finding (locking, money, auth, truthfulness), then rerun `.\mvnw.cmd clean verify`.

**Step 4: `README.md`**
- One-line pitch and scope disclaimer (simulation only, no real money/NPCI/PIN/OTP).
- Architecture diagram (spec §8 mermaid, updated with `risk-model`).
- Prerequisites: JDK 21 via toolchains (exact `toolchains.xml`), Docker Desktop.
- Quick start (`.env` from `.env.example`, `docker compose --profile stack up --build -d`, demo users).
- Demo script (magic amounts table, chaos episode injection).
- How to run tests (unit vs IT).
- ML pipeline commands (`generate`/`train`/`evaluate`/`benchmark`).
- Links to `docs/decisions.md`, `docs/evaluation-results.md`, `docs/threat-model.md`, `docs/screens/final/`, OpenAPI (admin).
- Known limitations (copied from spec §20 plus the threat model's accepted risks).

**Step 5: Commit** — `git add docs README.md && git commit -m "docs: threat model, audit fixes and README"`

### Task 4.7: Final verification and hand-off

Apply `verification-before-completion`, then `finishing-a-development-branch`.

```powershell
.\mvnw.cmd clean verify                                      # expect BUILD SUCCESS; record test counts per module
docker compose --profile stack down -v
.\mvnw.cmd clean package '-DskipTests'
docker compose --profile stack up --build -d
docker compose --profile stack ps                            # all healthy
Invoke-RestMethod http://localhost:8080/actuator/health      # {"status":"UP"}
.\scripts\fault-run.ps1 -Mode final                          # every row ok
docker compose --profile stack down
```

**Definition of done** (spec §21): each item needs evidence linked in the PR description.

| Item | Evidence |
|---|---|
| Normal top-up | `fault-run-final.json` row 50000 + screenshot |
| High-risk warning | Week-2 screenshots + `PaymentGateIT` |
| Lost callback | row 50001 + `ReconciliationIT` |
| Wallet-credit failure | `WalletDbFailureIT` |
| Duplicate callback | row 50002 + `WebhookIT.concurrentDuplicateDeliveriesCreditOnce` |
| Verified reversal/refund | rows 50008/50009 + `RecoveryIT` |
| Reproducible evaluation | `docs/evaluation-results.md` (seed 42) and the commands to regenerate it |

---

## Appendix A — Functional-requirement traceability

| FR | Tasks |
|---|---|
| FR-01 immutable intent | 1.2, 1.7, 1.8 |
| FR-02 timestamped signals, stale/missing marked | 2.7 |
| FR-03 score, level, explanation, expiry, model version | 2.3, 2.6, 2.8 |
| FR-04 recheck / informed continuation; block hard outage | 2.8, 2.9, 2.10 |
| FR-05 idempotent initiation, stable reference | 1.10, 1.11 |
| FR-06 validate, persist, dedupe notifications | 3.1, 3.2 |
| FR-07 verify status, amount, currency, reference before credit | 1.11, 3.2, 3.3 |
| FR-08 exactly-once credit | 1.2, 1.7, 3.2 |
| FR-09 detect mismatches, schedule reconciliation | 3.5 |
| FR-10 block new attempts for an unresolved intent | 1.2 (partial unique index), 1.11 |
| FR-11 evidence-backed customer status | 1.6, 3.4, 3.8 |
| FR-12 admin queue, history, exportable report | 3.9 |
| FR-13 prediction metadata, transitions, outcomes stored | 1.7 (audit), 2.8 (risk_assessments), 3.5 |

## Appendix B — Known risks to watch during execution

| Risk | Mitigation in this plan |
|---|---|
| Tribuo 4.3.2 ↔ protobuf 4.x on the Boot 4 classpath | Pinned to 3.25.6; gate test in Task 0.8; evidence recorded in D1 |
| Boot 4 package moves (test slices, `RestClientCustomizer`, Testcontainers 2) | Fix imports, never downgrade (§0.1); dependency tree to locate classes |
| springdoc ↔ Boot 4.1 compatibility | Checked first in Task 4.4; version recorded in D1 |
| Hibernate JSON mapping without Jackson 2 | No JPA JSONB fields; JdbcClient for JSONB tables (§0.1) |
| Clock/DB time skew in due/lease logic | App `Clock` passed as `:now`; Task 4.6 audit grep |
| In-memory telemetry and cooldowns (single instance) | Truthful after restart (UNKNOWN); documented as an accepted MVP risk |
| Simulator state is in-memory | It is a test double; reconciliation treats `NotFound` safely (re-initiate with the same key only for never-confirmed attempts) |
| Synthetic data ≠ real UPI behaviour | Every report carries the spec §20 disclaimer; no real-world accuracy claims |
