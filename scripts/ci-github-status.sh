#!/usr/bin/env bash
set -euo pipefail

STATE="${1:-}"
case "$STATE" in
  pending|success|failure|error) ;;
  *)
    echo "Usage: $0 <pending|success|failure|error>" >&2
    exit 2
    ;;
esac

if [ -z "${GITHUB_STATUS_TOKEN:-}" ]; then
  echo "[github-status] GITHUB_STATUS_TOKEN is not set; skipping GitHub commit status report (${STATE})."
  exit 0
fi

SHA="${CI_COMMIT_SHA:?Set CI_COMMIT_SHA}"
if [[ ! "$SHA" =~ ^[0-9a-fA-F]{7,64}$ ]]; then
  echo "ERROR: Invalid CI_COMMIT_SHA format." >&2
  exit 1
fi

GITHUB_REPO="${GITHUB_REPO:-Lakeserl/Mini-Banking}"
if [[ ! "$GITHUB_REPO" =~ ^[A-Za-z0-9._-]+/[A-Za-z0-9._-]+$ ]]; then
  echo "ERROR: Invalid GITHUB_REPO format (expected owner/repo)." >&2
  exit 1
fi

CONTEXT="${GITHUB_STATUS_CONTEXT:-gitlab/ci-pipeline}"
TARGET_URL="${CI_PIPELINE_URL:-}"
case "$STATE" in
  pending) DEFAULT_DESC="GitLab pipeline is running..." ;;
  success) DEFAULT_DESC="GitLab pipeline passed" ;;
  failure) DEFAULT_DESC="GitLab pipeline failed" ;;
  error) DEFAULT_DESC="GitLab pipeline errored" ;;
esac
DESCRIPTION="${GITHUB_STATUS_DESCRIPTION:-$DEFAULT_DESC}"

escape_json() {
  printf '%s' "$1" | sed 's/\\/\\\\/g; s/"/\\"/g' | tr -d '\n\r'
}

payload="$(printf '{"state":"%s","context":"%s","description":"%s"' \
  "$(escape_json "$STATE")" \
  "$(escape_json "$CONTEXT")" \
  "$(escape_json "${DESCRIPTION:0:140}")")"
if [ -n "$TARGET_URL" ]; then
  payload="${payload},\"target_url\":\"$(escape_json "$TARGET_URL")\""
fi
payload="${payload}}"

umask 077
cfg="$(mktemp)"
trap 'rm -f "$cfg"' EXIT
cat <<EOF > "$cfg"
header = "Accept: application/vnd.github+json"
header = "Authorization: Bearer ${GITHUB_STATUS_TOKEN}"
header = "X-GitHub-Api-Version: 2022-11-28"
header = "Content-Type: application/json"
EOF

curl -fsS --max-time 15 -K "$cfg" -X POST \
  -d "$payload" \
  "https://api.github.com/repos/${GITHUB_REPO}/statuses/${SHA}" >/dev/null

echo "[github-status] Reported '${STATE}' (${CONTEXT}) to ${GITHUB_REPO}@${SHA:0:7}."
