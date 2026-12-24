# Plan — release automation, blocked on the GitHub App workflow-file permission

Date: 2026-12-24 (Moscow). Author: the autonomous maintainer session of the
same day (see TODO.md session log, commits 654a758b..46c7e38f).

## What this delivers

`.github/workflows/release.yml` — a one-click release for the mirror:

- builds the signed ABI-split release APKs exactly like `build.yml`
  (`testReleaseUnitTest assembleRelease`, same JDK/SDK/Rust/hev steps,
  same secrets);
- resolves the tag from the checked-out `versionName` unless one is named
  (tag-push events use the pushed tag itself);
- points the tag at the exact tree being built, so a release always names
  the commit its APKs came from;
- verifies APK signatures (v1+v2+v3) and publishes the GitHub release with
  every APK attached via `gh release create`.

Triggers (no plain master push — `build.yml` already covers that):

- `workflow_dispatch` (Actions tab, optional tag input);
- push of a `v*` tag;
- push to the `release` branch — the automation path: a small commit there
  (e.g. updating `.release-trigger`) cuts a release from current master;
  the workflow checks out master, so the trigger commit never lands in the
  released tree.

## Why it is not on master yet

The session's write channel is a GitHub App (the GitHub MCP plugin). Pushing
any file under `.github/workflows/` requires the App to hold the repository
**Workflows: write** permission; without it the tree creation is refused
with `403 Resource not accessible by integration`. Normal files push fine —
six session commits did — but workflow files cannot pass, so the finished
workflow is parked in this plan instead.

## How to finish it (either way, ~2 minutes)

Option A — grant the permission once, future sessions automate everything:

1. GitHub → Settings → Applications → (the GitHub App the MCP plugin uses)
   → Repository permissions → **Workflows: Read and write**, scoped to
   `mx57/MSN-GUARD` (or "All repositories" if that is how it is installed).
2. Re-run this step from the next maintainer session: the workflow below is
   pushed verbatim as `ci: add one-click release workflow`, then the release
   is triggered by pushing any commit to a `release` branch created from
   master.

Option B — one-time manual add, no permission changes:

1. Save the YAML below to `.github/workflows/release.yml` at master.
2. `git add .github/workflows/release.yml && git commit -m "ci: add one-click release workflow" && git push`
3. Trigger the release (either):
   - Actions → "Release APK" → Run workflow (tag input can stay empty — it
     reads `versionName`), or
   - `git checkout -b release && git push origin release`, then push any
     small commit to that branch (e.g. bump a `.release-trigger` file).

## Release state at the time of this plan

- master is at `versionCode = 451`, `versionName = "3.2.2"` (46c7e38f,
  "fix: restore the original comment wrap in the version bump", on top of
  be5ee77a "release: bump version to 3.2.2 (451)").
- The first mirror release on this line will be tag **v3.2.2**. The version-
  pinned contract tests (tests/test_degraded_probe_contract.py,
  tests/test_masque_exit_node_contract.py) already pin 451/3.2.2, so the
  local gates are green for the released tree.
- Required repo secrets for the build itself (same as build.yml):
  AETHERY_KEYSTORE_BASE64, AETHERY_KEYSTORE_PASSWORD, AETHERY_KEY_ALIAS,
  AETHERY_KEY_PASSWORD, MSN_IDENTITY_RELAY_HMAC. If any is missing the
  workflow fails loudly at that step — the mirror-secrets note in TODO.md
  applies ("release secrets unavailable" → fix secrets, re-run).

## The workflow (verbatim)

```yaml
name: Release APK

# One click in the Actions tab ("Run workflow", optional tag input, defaults
# to the versionName in app/build.gradle.kts), a pushed v* tag, or a push to
# the "release" branch (automation path: one small commit there cuts a release
# from current master). Never runs on a plain master push — build.yml already
# covers that.
on:
  workflow_dispatch:
    inputs:
      tag:
        description: "Tag to release (e.g. v3.2.2); default: read from versionName"
        required: false
        default: ""
  push:
    branches: [release]
    tags: ["v*"]

permissions:
  contents: write

jobs:
  release:
    runs-on: ubuntu-latest
    steps:
      - name: Checkout code
        uses: actions/checkout@v4
        with:
          # Tags are needed for the "changes since previous release" notes.
          fetch-depth: 0

      # A push to the "release" branch is only a trigger: the release is cut
      # from current master, so the tag always names the exact tree the APKs
      # were built from, with no trigger-file commit inside it.
      - name: Build from master, not from the trigger branch
        if: github.ref == 'refs/heads/release'
        run: |
          git fetch origin master
          git checkout -q FETCH_HEAD

      - name: Set up JDK 17
        uses: actions/setup-java@v4
        with:
          java-version: '17'
          distribution: 'temurin'

      # aether/Compose/KGP request a JDK 21 toolchain. foojay (the resolver
      # Gradle downloads JDKs from) no longer lists Temurin or JetBrains for 21
      # — its redirect answers 400 — so it cannot fetch one. Install 21 here
      # and let Gradle's auto-detect find it instead of downloading.
      - name: Set up JDK 21
        uses: actions/setup-java@v4
        with:
          java-version: '21'
          distribution: 'temurin'

      - name: Setup Android SDK
        uses: android-actions/setup-android@v3
        with:
          packages: "ndk;26.3.11579264 cmake;3.22.1"
          accept-android-sdk-licenses: "true"

      - name: Install Rust and targets
        run: |
          curl --proto '=https' --tlsv1.2 -sSf https://sh.rustup.rs | sh -s -- -y
          source $HOME/.cargo/env
          rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android
          cargo install cargo-ndk
          echo "$HOME/.cargo/bin" >> $GITHUB_PATH

      - name: Setup signing keystore
        env:
          AETHERY_KEYSTORE_BASE64: ${{ secrets.AETHERY_KEYSTORE_BASE64 }}
          AETHERY_KEYSTORE_PASSWORD: ${{ secrets.AETHERY_KEYSTORE_PASSWORD }}
          AETHERY_KEY_ALIAS: ${{ secrets.AETHERY_KEY_ALIAS }}
          AETHERY_KEY_PASSWORD: ${{ secrets.AETHERY_KEY_PASSWORD }}
        run: |
          echo "$AETHERY_KEYSTORE_BASE64" | base64 -d > release.keystore
          cat > keystore.env <<EOF
          storePassword=$AETHERY_KEYSTORE_PASSWORD
          keyAlias=$AETHERY_KEY_ALIAS
          keyPassword=$AETHERY_KEY_PASSWORD
          EOF

      - name: Resolve the release tag
        run: |
          case "$GITHUB_REF" in
            refs/tags/*)
              # Tag push: the tag being released is the ref itself.
              TAG="${GITHUB_REF_NAME}"
              ;;
            *)
              # Manual dispatch or release-branch push: derive from the
              # checked-out tree's versionName unless the operator named one.
              TAG="${{ github.event.inputs.tag }}"
              if [ -z "$TAG" ]; then
                TAG="v$(grep -oP 'versionName = "\K[^"]+' app/build.gradle.kts)"
              fi
              ;;
          esac
          case "$TAG" in
            v*) ;;
            *) echo "refusing tag '$TAG': mirror releases are named v<versionName>" >&2; exit 1 ;;
          esac
          echo "TAG=$TAG" >> "$GITHUB_ENV"

      # The tag is created at the head this job is building, so the release
      # always names the exact tree the APKs come from. In tag-push mode the
      # tag exists already and this step only verifies it belongs to this
      # history; a re-run of a failed release finds its own tag and reuses it.
      - name: Point the tag at this build
        run: |
          if git rev-parse -q --verify "refs/tags/$TAG" >/dev/null; then
            git fetch --force origin "refs/tags/$TAG:refs/tags/$TAG"
            if ! git merge-base --is-ancestor HEAD "refs/tags/$TAG" && \
               ! git merge-base --is-ancestor "refs/tags/$TAG" HEAD; then
              echo "tag $TAG exists on unrelated history — refusing to move it" >&2; exit 1
            fi
            echo "tag $TAG already present"
          else
            git tag "$TAG"
            git push origin "refs/tags/$TAG"
          fi

      - name: Build hev-socks5-tunnel (ndk-build)
        run: |
          set -e
          NDK=$ANDROID_HOME/ndk/26.3.11579264
          if [ -d app/src/main/cpp/hev ]; then
            $NDK/ndk-build -C app/src/main/cpp/hev NDK_PROJECT_PATH=. APP_BUILD_SCRIPT=Android.mk NDK_APPLICATION_MK=Application.mk -j$(nproc)
            echo "hev libs:"; ls -lh app/src/main/cpp/hev/libs/*/* 2>/dev/null || true
            for abi in arm64-v8a armeabi-v7a x86_64; do src="app/src/main/cpp/hev/libs/$abi/libhev-socks5-tunnel.so"; dst="app/src/main/jniLibs/$abi/libhev-socks5-tunnel.so"; if [ -f "$src" ]; then mkdir -p "app/src/main/jniLibs/$abi"; cp "$src" "$dst"; echo "vendored hev $abi $(stat -c%s "$dst") bytes"; else echo "WARN: hev $abi not built"; fi; done
          else
            echo "hev source not present - skipping (legacy engine only)"
          fi

      - name: Grant execute permission for gradlew
        run: chmod +x gradlew

      - name: Build Release APKs
        env:
          AETHERY_KEYSTORE_PASSWORD: ${{ secrets.AETHERY_KEYSTORE_PASSWORD }}
          AETHERY_KEY_ALIAS: ${{ secrets.AETHERY_KEY_ALIAS }}
          AETHERY_KEY_PASSWORD: ${{ secrets.AETHERY_KEY_PASSWORD }}
          MSN_IDENTITY_RELAY_HMAC: ${{ secrets.MSN_IDENTITY_RELAY_HMAC }}
          ORG_GRADLE_PROJECT_org.gradle.java.installations.auto-download: 'false'
        run: |
          test -n "$MSN_IDENTITY_RELAY_HMAC" || { echo 'MSN_IDENTITY_RELAY_HMAC secret is required for relay builds' >&2; exit 1; }
          ./gradlew --no-parallel --max-workers=1 --stacktrace testReleaseUnitTest assembleRelease -PaetheryKeystore=release.keystore

      - name: Verify APK signatures
        run: |
          SIGNER=$(find "$ANDROID_HOME/build-tools" -name apksigner | sort -V | tail -1)
          for apk in app/build/outputs/apk/release/*.apk; do
            "$SIGNER" verify --verbose --print-certs "$apk" > "$apk.signing.txt"
            cat "$apk.signing.txt"
            "$SIGNER" verify --verbose --print-certs --min-sdk-version 23 --max-sdk-version 23 "$apk" > "$apk.v1.txt"
            grep -q "Verified using v1 scheme.*: true" "$apk.v1.txt"
            cat "$apk.v1.txt"
            for scheme in 2 3; do
              grep -q "Verified using v$scheme scheme.*: true" "$apk.signing.txt"
            done
          done

      - name: Publish the GitHub release
        env:
          GH_TOKEN: ${{ secrets.GITHUB_TOKEN }}
        run: |
          VERSION=$(grep -oP 'versionName = "\K[^"]+' app/build.gradle.kts)
          BUILT_FROM=$(git rev-parse --short=12 HEAD)
          NOTES=$(mktemp)
          {
            echo "MSN-GUARD ${VERSION} — release line of the mx57 working mirror."
            echo ""
            echo "Signed ABI-split APKs: arm64-v8a for modern devices, armeabi-v7a for older ones, universal for sideloading anything. Built from master at ${BUILT_FROM}."
            echo ""
            echo "## Changes since the previous release"
            PREV=$(git tag --list 'v*' --sort=-creatordate | grep -v "^$TAG\$" | head -1 || true)
            if [ -n "$PREV" ]; then
              git log --oneline "${PREV}..HEAD" | head -40 || true
            else
              git log --oneline -20
            fi
          } > "$NOTES"
          gh release create "$TAG" --verify-tag --title "MSN-GUARD ${VERSION}" --notes-file "$NOTES" \
            app/build/outputs/apk/release/*.apk
```

## Fallback if the workflow is unwanted

A release can also be cut by hand from the already-green `build.yml` run on
46c7e38f: tag `v3.2.2` at that commit, `gh release create v3.2.2
--verify-tag --title "MSN-GUARD 3.2.2"`, and attach the `apks` artifacts of
that run. The workflow above just removes the by-hand steps.
