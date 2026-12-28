#!/usr/bin/env bash
# Find and monitor the newest run of the release workflow.
set -Eeuo pipefail

REPO=""
INTERVAL=15
ONCE=0
WORKFLOW="release.yml"

usage() {
  cat <<'EOF'
Usage: scripts/watch-latest-release-run.sh [options]

Finds the newest GitHub Actions release workflow run and follows it. If a
newer release run appears while waiting, monitoring switches to that run.

Options:
  -R, --repo OWNER/REPO   Repository (default: inferred from gh)
  -i, --interval SECONDS  Poll interval (default: 15)
      --once              Print the newest run once; do not wait
  -h, --help              Show this help

Requirements: GitHub CLI (gh), jq, and an authenticated gh session.
EOF
}

while (($#)); do
  case "$1" in
    -R|--repo) (($# >= 2)) || { echo "Missing repository value" >&2; exit 2; }; REPO=$2; shift 2 ;;
    -i|--interval) (($# >= 2)) || { echo "Missing interval value" >&2; exit 2; }; INTERVAL=$2; shift 2 ;;
    --once) ONCE=1; shift ;;
    -h|--help) usage; exit 0 ;;
    *) echo "Unknown option: $1" >&2; usage >&2; exit 2 ;;
  esac
done

[[ "$INTERVAL" =~ ^[1-9][0-9]*$ ]] || { echo "Interval must be a positive integer" >&2; exit 2; }
command -v gh >/dev/null 2>&1 || { echo "GitHub CLI (gh) is required." >&2; exit 1; }
command -v jq >/dev/null 2>&1 || { echo "jq is required." >&2; exit 1; }
gh auth status >/dev/null

if [[ -z "$REPO" ]]; then
  REPO=$(gh repo view --json nameWithOwner --jq .nameWithOwner)
fi
[[ -n "$REPO" ]] || { echo "Could not determine repository. Use --repo OWNER/REPO." >&2; exit 1; }

get_latest_run() {
  gh run list --repo "$REPO" --workflow "$WORKFLOW" --limit 1 \
    --json databaseId,status,conclusion,createdAt,displayTitle,url,headBranch
}

format_run() {
  jq -r '"Run #\(.databaseId) | \(.status)\(if .conclusion then " / " + .conclusion else "" end) | \(.createdAt) | \(.displayTitle)\n\(.url)"'
}

echo "Repository: $REPO"
echo "Workflow: $WORKFLOW"
echo "Polling every ${INTERVAL}s for the newest run."

last_signature=""
current_id=""
while :; do
  runs=$(get_latest_run) || { echo "Unable to query workflow runs." >&2; exit 1; }
  if [[ $(jq 'length' <<<"$runs") -eq 0 ]]; then
    if ((ONCE)); then echo "No release workflow runs found."; exit 0; fi
    echo "No release runs found yet; checking again in ${INTERVAL}s..."
    sleep "$INTERVAL"
    continue
  fi

  run=$(jq '.[0]' <<<"$runs")
  id=$(jq -r '.databaseId' <<<"$run")
  signature=$(jq -c '[.databaseId,.status,.conclusion]' <<<"$run")

  if [[ "$id" != "$current_id" ]]; then
    current_id=$id
    echo
    echo "Now monitoring the newest release run:"
    jq -r ' "Run #\(.databaseId) | \(.displayTitle) | branch: \(.headBranch)\nCreated: \(.createdAt)\nURL: \(.url)"' <<<"$run"
    last_signature=""
  fi

  if [[ "$signature" != "$last_signature" ]]; then
    format_run <<<"$run"
    last_signature=$signature
  fi

  if ((ONCE)); then exit 0; fi

  status=$(jq -r '.status' <<<"$run")
  if [[ "$status" == "completed" ]]; then
    conclusion=$(jq -r '.conclusion // "unknown"' <<<"$run")
    if [[ "$conclusion" == "success" ]]; then
      echo "Latest release workflow completed successfully."
      exit 0
    fi
    echo "Latest release workflow completed: $conclusion" >&2
    exit 1
  fi

  sleep "$INTERVAL"
done
