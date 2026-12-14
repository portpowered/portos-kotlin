# Releasing portos-kotlin

A `vX.Y.Z` tag releases `com.portoperatingsystem:portos` to three places:

- **GitHub release:** the jars, created by the Release workflow.
- **JitPack:** builds the tag the first time someone asks for it, as `com.github.portpowered:portos-kotlin:vX.Y.Z`.
  It needs no setup.
- **Maven Central:** published by the Release workflow through the Sonatype Central Portal. It is signed with GPG, and
  runs only once the four secrets below exist.

## How a release happens

1. Contract updates arrive as pull requests from the daily **Contract update** workflow
   (`.github/workflows/contract-update.yml`). The workflow:
   - reads `next` on `@portpowered/reference-data`;
   - when that is newer than `contract.json`'s `referenceData`, runs `scripts/generate.sh update` and
     `./gradlew build`;
   - pushes `contract/reference-data-<version>` and opens a pull request whose title starts with `feat!:`, `feat:` or
     `fix:` (from `portos-sdkgen diff`).

   You can also run it by hand from the Actions tab with any dist-tag or exact version.

   A pull request opened with `GITHUB_TOKEN` does not start CI, although the workflow already ran the same build. To
   run CI on it, push an empty commit to the branch, or close and reopen the pull request. If GitHub Actions may not
   create pull requests here, the workflow opens an issue that links the branch instead.
2. Pick the version from the commits since the last tag. While at 0.x, `feat!:` and `feat:` bump the minor and `fix:`
   bumps the patch. In one pull request, set `VERSION_NAME` in `gradle.properties` and `SDK_VERSION` in
   `src/main/kotlin/com/portoperatingsystem/portos/Transport.kt` (a unit test keeps the two equal), add a
   `CHANGELOG.md` entry, and merge it.
3. Tag `main` and push the tag:

   ```sh
   git tag v0.1.1 && git push origin v0.1.1
   ```

4. **Release** (`.github/workflows/release.yml`) runs CI on the tag, checks that the tag is `v` + `VERSION_NAME`, and
   then:
   - `github-release` runs `./gradlew publishToMavenLocal` and creates the GitHub release with the jar, sources jar,
     POM and Gradle module file. A tag with a suffix, such as `v0.2.0-rc.1`, becomes a pre-release.
   - `maven-central` runs `./gradlew publishAndReleaseToMavenCentral`, which signs, uploads to the Central Portal and
     releases once validation passes. New versions appear on Maven Central within about 30 minutes. Without the
     secrets, this job prints a notice and skips.
5. Warm JitPack and check that it builds:

   ```sh
   curl -s https://jitpack.io/api/builds/com.github.portpowered/portos-kotlin/v0.1.1
   ```

Rollback is fix-forward. Maven Central versions are immutable, so publish a patch.

## Minimum consumer Kotlin

Apps on **Kotlin 2.0** or later must be able to use every release. A consumer compiler reads metadata up to one minor
version newer than itself, and Gradle resolves the newest stdlib any dependency asks for, so `build.gradle.kts` holds:

- `languageVersion` and `apiVersion` at 2.0, so the metadata is 2.0;
- `coreLibrariesVersion` at 2.0.21, so the POM and module file ask for kotlin-stdlib 2.0.21;
- kotlinx-serialization 1.7.3 and kotlinx-coroutines 1.9.0, the newest releases built with Kotlin 2.0;
- the Kotlin compiler at 2.3.x, the newest line that still accepts language version 2.0 (2.4 accepts 2.1 at the
  oldest, 2.5 accepts 2.2).

CI's **consumer on Kotlin 2.0** job publishes to Maven Local and runs [`consumer-check/`](consumer-check), an app on
Kotlin 2.0.21 with its own Gradle 8 wrapper. It fails if the artifact pulls a stdlib newer than 2.0.x, or if Kotlin 2.0
cannot compile against it. Do not bump these to make a dependency update fit; raising the minimum is a breaking change
that needs a minor version, a CHANGELOG entry, and new text in the README's Requirements and on the website.

After a release, check the JitPack build the same way:

```sh
cd consumer-check && ./gradlew run -PportosRepo=https://jitpack.io -PportosCoordinates=com.github.portpowered:portos-kotlin:vX.Y.Z
```

## One-time setup: Maven Central (owner)

Do this once, signed in as the organization owner. Never commit any of these values.

1. **Central Portal account.** Sign in at <https://central.sonatype.com>, with GitHub or an email account that the
   organization controls.
2. **Namespace.** Go to *Namespaces* > *Add Namespace* and enter `com.portoperatingsystem`. The portal shows a
   verification key. Add it as a DNS **TXT** record on `portoperatingsystem.com` (name `@`, value the key), wait for
   DNS to propagate, then click *Verify Namespace*. After it verifies, you may remove the record.
   - Alternative without DNS: `io.github.portpowered`. Verify it by creating the temporary public repository the
     portal names under `portpowered`. Then set `GROUP=io.github.portpowered` in `gradle.properties` and update the
     README coordinates.
3. **User token.** Go to *Account* (top right) > *Generate User Token*. It shows a username and a password. Those are
   the publishing credentials, not your sign-in password.
4. **GPG signing key.** On a trusted machine:

   ```sh
   gpg --full-generate-key                 # RSA and RSA, 4096 bits, an expiry, a passphrase
   gpg --list-secret-keys --keyid-format long
   gpg --keyserver keyserver.ubuntu.com --send-keys <KEY_ID>   # Central checks signatures against public keyservers
   gpg --keyserver keys.openpgp.org --send-keys <KEY_ID>
   gpg --armor --export-secret-keys <KEY_ID> > signing-key.asc   # becomes SIGNING_KEY; delete the file afterwards
   ```

5. **Repository secrets** on `portpowered/portos-kotlin` (*Settings* > *Secrets and variables* > *Actions*, or `gh`):

   ```sh
   gh secret set MAVEN_CENTRAL_USERNAME -R portpowered/portos-kotlin   # token username from step 3
   gh secret set MAVEN_CENTRAL_PASSWORD -R portpowered/portos-kotlin   # token password from step 3
   gh secret set SIGNING_KEY -R portpowered/portos-kotlin < signing-key.asc
   gh secret set SIGNING_KEY_PASSWORD -R portpowered/portos-kotlin     # the key's passphrase
   ```

6. **Publish a tag that already exists.** Re-run its Release workflow from the Actions tab (*Re-run all jobs*). The
   GitHub release is reused, its assets are refreshed, and `maven-central` publishes. Later tags publish
   automatically.

The build maps the secrets to the Gradle properties the
[vanniktech maven-publish plugin](https://vanniktech.github.io/gradle-maven-publish-plugin/central/) reads:
`mavenCentralUsername`, `mavenCentralPassword`, `signingInMemoryKey` and `signingInMemoryKeyPassword`. Signing is
turned on only when a key is present, so `publishToMavenLocal` and JitPack build without one.

## Generator and contract pins

`contract.json` pins both inputs of `src/generated/`:

- `referenceData` is the `@portpowered/reference-data` version. The contract-update workflow moves it.
- `sdkgen` is the `portos-sdkgen` commit (or tag) to run. Move it by hand in a pull request, run
  `scripts/generate.sh`, and commit the result. CI fails if `src/generated/` differs from what the pins produce.
