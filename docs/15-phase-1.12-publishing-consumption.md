# 15 — Step 1.12: Publishing and independent consumption

## Goal

Turn the Core Java engine into versioned, reusable JARs that independent microservices can resolve at build time. Keep Phase 1 free of SLF4J, Log4j, Logback and Spring. The built-in Gradle `maven-publish` plugin produces Maven-compatible artifacts; no JFrog-specific Gradle plugin is required for ordinary Maven publication.

| Maven coordinate at release version 0.1.0 | Contents |
|---|---|
| `com.enterprise.logging:logging-api:0.1.0` | Contracts, immutable event, levels, CustomMDC |
| `com.enterprise.logging:logging-core:0.1.0` | Runtime, loggers, dispatch, appenders, formatters, security, metrics |

Both modules use the same version. Each publication includes the binary JAR, source JAR, POM and Gradle module metadata. Core's Gradle `api project(':logging-api')` dependency becomes a compile-scope dependency in the Maven POM. API has no runtime dependencies. JUnit and demonstration programs remain outside the published binary JARs.

## 1. Publish and verify locally

From the repository root (Git Bash on Windows, Linux or macOS):

```bash
./gradlew clean build
./gradlew -PlibraryVersion=0.1.0 verifyPublishedArtifacts
./gradlew -p examples/published-consumer -PlibraryVersion=0.1.0 --refresh-dependencies clean run
```

For PowerShell, use `.\gradlew.bat` in place of `./gradlew`.

- `verifyPublishedArtifacts` depends on `publishVerification`, which publishes both modules into the isolated repository at `build/maven-repository`.
- It inspects the binary and source JARs and verifies Maven POM coordinates and dependency scopes.
- The third command runs an independent Gradle project, not a subproject of the library. It resolves using Maven POM metadata, then verifies that the API and core classes actually came from JARs.
- Expected final message: `PUBLISHED CONSUMER VERIFIED: both versioned JARs resolved and logging succeeded.` The demo also verifies async delivery, MDC and masking, disabled filtering, and orderly shutdown.

The release repository paths include `build/maven-repository/com/enterprise/logging/logging-core/0.1.0/` and the equivalent `logging-api/0.1.0/`. Module build outputs are also under each module's `build/libs`. Do not run root clean between publication and consumption because that deletes the staging repository. To test the default snapshot, omit `-PlibraryVersion=0.1.0` in both commands; Maven snapshot artifacts in the staging repository use timestamped filenames.

The regular `clean build` does not publish remotely. CI uses its own isolated repository for fixed-release and snapshot verification.

## 2. How another microservice uses it

For a Gradle service, point `repositories` at the Maven-format repository and declare:

```groovy
dependencies {
    implementation 'com.enterprise.logging:logging-core:0.1.0'
}
```

For a Maven service:

```xml
<dependency>
    <groupId>com.enterprise.logging</groupId>
    <artifactId>logging-core</artifactId>
    <version>0.1.0</version>
</dependency>
```

The build tool resolves API transitively; there is no need to copy JAR files manually or deploy a logging HTTP service. The consumer creates one configured runtime within its own JVM and closes it at lifecycle shutdown. A second independent service can use the same artifact version with a different service name. See the runnable source under `examples/published-consumer`.

For a local Maven cache instead of the isolated staging repository:

```bash
./gradlew -PlibraryVersion=0.1.0 publishToMavenLocal
./gradlew -p examples/published-consumer -PlibraryVersion=0.1.0 -PuseMavenLocal=true --refresh-dependencies run
```

This writes into the user's usual Maven local repository (normally `~/.m2/repository`), rather than the build directory.

## 3. Optional JFrog Artifactory publication

Artifactory is a Maven-compatible binary artifact repository. Obtain an existing Maven local repository URL that permits deployment, a username and a scoped access token. Select a snapshot repository for `-SNAPSHOT` versions and a release repository for fixed versions according to your organization's policies.

Example configuration in Git Bash (replace the example URL with your actual repository URL):

```bash
export ARTIFACTORY_URL='https://your-company.jfrog.io/artifactory/libs-snapshot-local'
read -r -p 'Artifactory username: ' ARTIFACTORY_USERNAME
export ARTIFACTORY_USERNAME
read -r -s -p 'Artifactory access token: ' ARTIFACTORY_TOKEN
echo
export ARTIFACTORY_TOKEN

./gradlew -PpublishToArtifactory=true -PlibraryVersion=0.1.0-SNAPSHOT --no-configuration-cache publishArtifactory
```

Both checks run before remote deployment, and API publishes before core. The two independent module deployments are not atomic: if a deployment fails after the first succeeds, inspect the repository and resolve the partial publication according to your repository policies. Do not overwrite an already published fixed release; increment the version for a changed release.

Next, use read-authorized credentials (preferably separate from the deploy token), and resolve from the actual repository:

```bash
./gradlew -p examples/published-consumer -PuseArtifactory=true -PlibraryVersion=0.1.0-SNAPSHOT --refresh-dependencies --no-configuration-cache run
unset ARTIFACTORY_TOKEN ARTIFACTORY_USERNAME ARTIFACTORY_URL
```

Credentials are never committed or passed as command-line arguments. The code requires an explicit publishing flag, an HTTPS repository URL without embedded credentials, and separately supplied username/token. The URL is not registered as a repository by default. Do not paste tokens into chats, build logs or source files.

CI checks the remote task graph with synthetic credentials and `--dry-run`; it does not contact Artifactory. Real deployment and remote resolution remain unverified until a configured repository is available. For production, use protected release workflows, a secure CI secret store, a least-privileged deploy identity, an appropriate version and repository retention/promotion policy. Signing and release promotion are not implemented in this step.

## 4. Versioning and troubleshooting

The default version remains `0.1.0-SNAPSHOT`. Override it consistently using `-PlibraryVersion=MAJOR.MINOR.PATCH` (optional `-SNAPSHOT` suffix). A snapshot is a development build which may change; fixed released artifacts should remain immutable. Under semantic versioning, breaking public API changes require a major version change after 1.0.0; versions before 1.0.0 indicate initial development.

| Symptom | Check |
|---|---|
| Dependency cannot be resolved | Repository URL, version, path and successful publication; run consumer with the same version |
| API class not found | Core's transitive dependency in its POM and availability of the corresponding API artifact |
| 401 / 403 | Valid token, correct account and repository read/deploy permissions |
| 404 | Maven repository URL and artifact path; availability of the matching snapshot or release |
| Snapshot changes not visible | Use `--refresh-dependencies` for local verification |
| Failed remote publication | Check repository permissions/version policy, and whether API was already deployed |

## 5. Interview questions

**Why use two modules?** Separate the stable public contract from implementation, preserve dependency direction and let core export the API transitively.

**What is the difference between a JAR, a POM and Artifactory?** The JAR holds compiled code; the POM describes coordinates and dependencies; Artifactory hosts and serves those artifacts. It is not a log collector.

**Why not publish one fat JAR?** Normal Maven dependency resolution avoids embedding duplicate API classes, supports version conflict resolution and keeps dependencies explicit. Both modules here contain only their own code.

**What is the benefit of publishing a library rather than copying classes into services?** Reuse one maintained version, independently upgrade service dependencies, and automate repeatable builds. Each service still owns its own logger runtime.

**Does publishing make async logging lossless?** No. Queue limits, sink failures and abrupt process termination still have the documented loss semantics. Artifact publication does not change runtime reliability.

This completes the Phase 1 packaging implementation. A real Artifactory deployment is optional and environment-dependent. Phase 2 uses a separate SLF4J/Logback Spring Boot integration without replacing this independent Core Java engine.
