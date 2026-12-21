# Release APK signing

CI releases use a persistent, project-specific Android signing key. The release
workflow checks the APK's SHA-256 certificate fingerprint before uploading it.

## One-time setup (before merging the signing workflow)

On a trusted Linux machine with Java/keytool, OpenSSL and an authenticated
GitHub CLI (`gh auth login`), run the following. If you have an existing
release keystore whose certificate matches your current APKs, **reuse that
key instead of generating a new one**. The CI configuration expects a PKCS12
keystore with alias `release` and the same store/key password.

```bash
(
  set -euo pipefail
  umask 077
  repo="voidnullvalue/Icsee-android"
  dir="$HOME/.local/share/android-release-keys/Icsee-android"

  existing="$(gh secret list --repo "$repo" --json name --jq '.[].name')"
  if grep -Eq '^ANDROID_SIGNING_(KEYSTORE|PASSWORD|CERT_SHA256)$' <<< "$existing"; then
    echo "Signing secrets already exist; refusing to overwrite them." >&2
    exit 1
  fi
  mkdir -p "$dir"
  if [[ ! -e "$dir/release.p12" && ! -e "$dir/password" ]]; then
    openssl rand -hex 32 > "$dir/password"
    export RELEASE_KEYSTORE_PASSWORD="$(cat "$dir/password")"
    keytool -genkeypair -alias release -keyalg RSA -keysize 3072 \
      -validity 10000 -dname "CN=Icsee-android Release" \
      -storetype PKCS12 -keystore "$dir/release.p12" \
      -storepass:env RELEASE_KEYSTORE_PASSWORD
  fi
  export RELEASE_KEYSTORE_PASSWORD="$(cat "$dir/password")"
  fingerprint="$(keytool -exportcert -alias release -storetype PKCS12 \
    -keystore "$dir/release.p12" -storepass:env RELEASE_KEYSTORE_PASSWORD \
    | sha256sum | cut -d ' ' -f 1)"

  base64 -w0 "$dir/release.p12" | gh secret set ANDROID_SIGNING_KEYSTORE --repo "$repo"
  printf '%s' "$RELEASE_KEYSTORE_PASSWORD" | gh secret set ANDROID_SIGNING_PASSWORD --repo "$repo"
  printf '%s' "$fingerprint" | gh secret set ANDROID_SIGNING_CERT_SHA256 --repo "$repo"
  printf 'Back up %s securely. Signing certificate SHA-256: %s\n' "$dir" "$fingerprint"
)
```

The command refuses to overwrite existing signing secrets. If an upload was
interrupted, use the saved keystore and password to finish the missing secrets;
do not generate another key.

Keep the PKCS12 file and its password backed up in secure storage **outside the
repository**. GitHub Actions secrets cannot be retrieved later. Never commit
the keystore/password, upload them as artifacts, or rotate the key casually.

## Existing installations

Earlier CI APKs were signed with runner-generated debug keys. Unless you have
the private key matching a particular existing APK, Android will require a
one-time uninstall/reinstall (which can remove local app data). Future releases
signed with the configured key can update in place, subject to normal version
and Android compatibility rules.

Pull request/debug builds do not need the release key. Releases fail rather
than publish if signing secrets are missing or the certificate does not match.
