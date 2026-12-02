#!/usr/bin/env bash
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
PASS_COUNT=0
FAIL_COUNT=0

assert_eq() {
  local expected="$1"
  local actual="$2"
  local msg="$3"
  if [ "$expected" != "$actual" ]; then
    echo "FAIL: $msg (expected='$expected', actual='$actual')" >&2
    return 1
  fi
}

assert_contains() {
  local haystack="$1"
  local needle="$2"
  local msg="$3"
  if ! printf '%s\n' "$haystack" | grep -Fq -- "$needle"; then
    echo "FAIL: $msg (missing '$needle' in output)" >&2
    printf -- '--- OUTPUT ---\n%s\n--------------\n' "$haystack" >&2
    return 1
  fi
}

assert_not_contains() {
  local haystack="$1"
  local needle="$2"
  local msg="$3"
  if printf '%s\n' "$haystack" | grep -Fq -- "$needle"; then
    echo "FAIL: $msg (unexpected '$needle' in output)" >&2
    return 1
  fi
}

setup_mock_env() {
  TEST_TMP="$(mktemp -d)"
  MOCK_BIN="$TEST_TMP/bin"
  MOCK_LOG="$TEST_TMP/docker.log"
  mkdir -p "$MOCK_BIN" "$TEST_TMP/backups/dev" "$TEST_TMP/backups/prod"
  : > "$MOCK_LOG"

  cat <<'EOF' > "$MOCK_BIN/df"
#!/usr/bin/env bash
echo "Filesystem 1048576-blocks Used Available Capacity Mounted on"
echo "/dev/sda1 50000 10000 ${MOCK_FREE_MB:-8192} 20% /"
EOF
  chmod +x "$MOCK_BIN/df"

  cat <<'EOF' > "$MOCK_BIN/curl"
#!/usr/bin/env bash
if [ "${MOCK_CURL_FAIL:-0}" = "1" ]; then
  exit 7
fi
printf '{"status":"UP"}\n'
EOF
  chmod +x "$MOCK_BIN/curl"

  cat <<'EOF' > "$MOCK_BIN/docker"
#!/usr/bin/env bash
echo "docker $*" >> "$MOCK_LOG"
case "$1" in
  login|logout|image|images)
    if [ "$1" = "images" ]; then
      printf '%s\n' "${MOCK_DEV_IMAGES:-}"
    fi
    exit 0
    ;;
  compose)
    shift
    compose_file=""
    project_name=""
    while [ $# -gt 0 ]; do
      case "$1" in
        -f) compose_file="$2"; shift 2 ;;
        -p) project_name="$2"; shift 2 ;;
        *) break ;;
      esac
    done
    # Enforce real Docker Compose YAML interpolation failures when -f is used without required vars
    if [ -n "$compose_file" ]; then
      if [[ "$compose_file" == *"prod"* ]]; then
        if [ -z "${POSTGRES_PASSWORD:-}" ] || [ -z "${DB_PASSWORD:-}" ] || [ -z "${PROD_JWT_ISSUER_URI:-}" ] || [ -z "${PROD_JWT_AUDIENCES:-}" ] || [ -z "${IMAGE_REF:-}" ] || [ -z "${WITHDRAWAL_ACCOUNT_HASH_PEPPER:-}" ]; then
          echo "ERROR: missing required prod compose env vars for -f $compose_file" >&2
          exit 1
        fi
      elif [[ "$compose_file" == *"dev"* ]]; then
        if [ -z "${POSTGRES_PASSWORD:-}" ] || [ -z "${DB_PASSWORD:-}" ] || [ -z "${JWT_SECRET:-}" ]; then
          echo "ERROR: missing required dev compose env vars for -f $compose_file" >&2
          exit 1
        fi
      fi
    fi

    target="$project_name"
    if [ -z "$target" ]; then
      if [[ "$compose_file" == *"prod"* ]]; then target="mini-banking-prod"; else target="mini-banking"; fi
    fi

    subcmd="${1:-}"
    shift || true
    case "$subcmd" in
      ps)
        if [ "${MOCK_COMPOSE_PS_FAIL:-0}" = "1" ]; then
          echo "ERROR: Cannot connect to the Docker daemon" >&2
          exit 1
        fi
        service_filter=""
        include_all=0
        for arg in "$@"; do
          case "$arg" in
            -q) ;;
            -a|--all) include_all=1 ;;
            *) service_filter="$arg" ;;
          esac
        done
        if [ "$target" = "mini-banking-prod" ]; then
          if [ "$service_filter" = "app" ]; then
            [ "${MOCK_PROD_APP_RUNNING:-0}" = "1" ] && echo "prod-app-cid"
            [ "$include_all" = "1" ] && [ "${MOCK_PROD_APP_EXITED:-0}" = "1" ] && echo "prod-app-exited-cid"
          elif [ "$service_filter" = "postgres" ]; then
            [ "${MOCK_PROD_PG_RUNNING:-1}" = "1" ] && echo "prod-pg-cid"
          else
            [ "${MOCK_PROD_APP_RUNNING:-0}" = "1" ] && echo "prod-app-cid"
            [ "${MOCK_PROD_OTHER_RUNNING:-0}" = "1" ] && echo "prod-kafka-cid"
          fi
        else
          if [ "$service_filter" = "app" ]; then
            [ "${MOCK_DEV_APP_RUNNING:-0}" = "1" ] && echo "dev-app-cid"
            [ "$include_all" = "1" ] && [ "${MOCK_DEV_APP_EXITED:-0}" = "1" ] && echo "dev-app-exited-cid"
          elif [ "$service_filter" = "postgres" ]; then
            [ "${MOCK_DEV_PG_RUNNING:-1}" = "1" ] && echo "dev-pg-cid"
          else
            [ "${MOCK_DEV_APP_RUNNING:-0}" = "1" ] && echo "dev-app-cid"
            [ "${MOCK_DEV_OTHER_RUNNING:-0}" = "1" ] && echo "dev-kafka-cid"
          fi
        fi
        exit 0
        ;;
      down|stop|up|pull|logs)
        exit 0
        ;;
    esac
    ;;
  exec)
    if [[ "$*" == *"pg_dump"* ]]; then
      if [ "${MOCK_PG_DUMP_FAIL:-0}" = "1" ]; then
        echo "pg_dump: error: mock failure" >&2
        exit 1
      fi
      if [ "${MOCK_PG_DUMP_EMPTY:-0}" = "1" ]; then
        exit 0
      fi
      printf 'PGDMP_FAKE_ARCHIVE_DATA\n'
      exit 0
    elif [[ "$*" == *"pg_restore"* ]]; then
      cat >/dev/null
      if [ "${MOCK_PG_RESTORE_FAIL:-0}" = "1" ]; then
        echo "pg_restore: error: mock corrupt archive" >&2
        exit 1
      fi
      exit 0
    elif [[ "$*" == *"psql"* ]]; then
      if [ "${MOCK_DB_EXISTS:-1}" = "1" ]; then
        printf '1\n'
      else
        printf '\n'
      fi
      exit 0
    fi
    exit 0
    ;;
  inspect)
    if [[ "$*" == *".Config.Image"* ]]; then
      printf '%s\n' "${MOCK_RUNNING_IMAGE:-}"
      exit 0
    fi
    printf 'Status=running ExitCode=0 OOMKilled=false\n'
    exit 0
    ;;
  run)
    exit 0
    ;;
esac
exit 0
EOF
  chmod +x "$MOCK_BIN/docker"
}

run_case() {
  local name="$1"
  shift
  setup_mock_env
  set +e
  ( set -euo pipefail; "$@" )
  local rc=$?
  set -e
  if [ "$rc" -eq 0 ]; then
    echo "PASS: $name"
    PASS_COUNT=$((PASS_COUNT + 1))
  else
    echo "FAIL: $name" >&2
    FAIL_COUNT=$((FAIL_COUNT + 1))
  fi
  rm -rf "$TEST_TMP"
}

test_1_dev_backup_blocked_when_prod_containers_running_without_prod_env_vars() {
  # Note: NO PROD_* vars in env (realistic dev job) and only prod kafka/pg running (non-app)
  set +e
  out=$(PATH="$MOCK_BIN:$PATH" MOCK_LOG="$MOCK_LOG" MOCK_PROD_OTHER_RUNNING=1 \
    DEV_BACKUP_DIR="$TEST_TMP/backups/dev" \
    DEV_POSTGRES_SUPER_USER=lakeserl DEV_POSTGRES_SUPER_PASSWORD=dummy \
    DEV_DB_URL=jdbc:postgresql://postgres:5432/walletledger_dev \
    DEV_DB_USERNAME=mb_dev DEV_DB_PASSWORD=dummy DEV_JWT_SECRET=dummy-secret-32-bytes-minimum-0000 \
    bash "$REPO_ROOT/scripts/ci-backup.sh" dev 2>&1)
  rc=$?
  set -e
  [ "$rc" -ne 0 ] || { echo "Expected non-zero exit when prod containers running"; return 1; }
  assert_contains "$out" "docker compose -p mini-banking-prod down -t 35" "actionable project-scoped prod stop hint"
  assert_not_contains "$(cat "$MOCK_LOG")" "mini-banking-prod down" "must not tear down prod"
}

test_2_backup_fails_when_disk_below_2048mb() {
  set +e
  out=$(PATH="$MOCK_BIN:$PATH" MOCK_LOG="$MOCK_LOG" MOCK_FREE_MB=512 \
    DEV_BACKUP_DIR="$TEST_TMP/backups/dev" \
    DEV_POSTGRES_SUPER_USER=lakeserl DEV_POSTGRES_SUPER_PASSWORD=dummy \
    DEV_DB_URL=jdbc:postgresql://postgres:5432/walletledger_dev \
    DEV_DB_USERNAME=mb_dev DEV_DB_PASSWORD=dummy DEV_JWT_SECRET=dummy-secret-32-bytes-minimum-0000 \
    bash "$REPO_ROOT/scripts/ci-backup.sh" dev 2>&1)
  rc=$?
  set -e
  [ "$rc" -ne 0 ] || { echo "Expected non-zero exit when disk < 2048 MB"; return 1; }
  assert_contains "$out" "2048" "disk threshold message"
  assert_not_contains "$(cat "$MOCK_LOG")" "pg_dump" "must not run pg_dump on low disk"
}

test_3_prod_backup_stops_dev_without_dev_vars_quiesces_prod_verifies_and_rotates() {
  for i in $(seq -w 1 16); do
    printf 'old' > "$TEST_TMP/backups/prod/prod-202601${i}-000000.dump"
    touch -d "2026-01-${i} 00:00:00" "$TEST_TMP/backups/prod/prod-202601${i}-000000.dump"
  done
  # Realistic prod job: NO JWT_SECRET / DEV_* vars exported!
  PATH="$MOCK_BIN:$PATH" MOCK_LOG="$MOCK_LOG" MOCK_DEV_OTHER_RUNNING=1 MOCK_PROD_APP_RUNNING=1 \
    PROD_BACKUP_DIR="$TEST_TMP/backups/prod" \
    PROD_POSTGRES_SUPER_USER=postgres PROD_POSTGRES_SUPER_PASSWORD=dummy \
    PROD_DB_URL=jdbc:postgresql://postgres:5432/walletledger_prod \
    PROD_DB_USERNAME=mb_prod_app PROD_DB_PASSWORD=dummy \
    PROD_JWT_ISSUER_URI=https://issuer.example.test/realms/mini-banking \
    IMAGE_REF=registry.example/mini-banking:v1.0.0 \
    bash "$REPO_ROOT/scripts/ci-backup.sh" prod
  log="$(cat "$MOCK_LOG")"
  assert_contains "$log" "compose -p mini-banking down -t 35" "stops dev stack via -p without dev vars"
  assert_contains "$log" "docker-compose.prod.yml stop -t 35 app" "quiesces prod app"
  assert_contains "$log" "pg_dump -Fc" "runs custom-format pg_dump"
  assert_contains "$log" "pg_restore --list" "verifies archive inside postgres container"
  count=$(find "$TEST_TMP/backups/prod" -maxdepth 1 -name '*.dump' | wc -l)
  assert_eq "14" "$count" "rotates prod backups keeping 14"
}

test_4_prod_online_backup_skips_when_dev_containers_active() {
  out=$(PATH="$MOCK_BIN:$PATH" MOCK_LOG="$MOCK_LOG" MOCK_DEV_OTHER_RUNNING=1 \
    PROD_BACKUP_DIR="$TEST_TMP/backups/prod" \
    PROD_POSTGRES_SUPER_USER=postgres PROD_POSTGRES_SUPER_PASSWORD=dummy \
    PROD_DB_URL=jdbc:postgresql://postgres:5432/walletledger_prod \
    PROD_DB_USERNAME=mb_prod_app PROD_DB_PASSWORD=dummy \
    PROD_JWT_ISSUER_URI=https://issuer.example.test/realms/mini-banking \
    IMAGE_REF=registry.example/mini-banking:v1.0.0 \
    bash "$REPO_ROOT/scripts/ci-backup.sh" prod --online 2>&1)
  assert_contains "$out" "Skipping online prod backup" "logs clean skip"
  assert_not_contains "$(cat "$MOCK_LOG")" "down -t 35" "must not stop active dev"
}

test_5_prod_migrate_uses_env_only_java_tool_options_and_revokes_flyway_history() {
  PATH="$MOCK_BIN:$PATH" MOCK_LOG="$MOCK_LOG" \
    PROD_DB_URL="jdbc:postgresql://postgres:5432/custom_prod_db?sslmode=require" \
    PROD_DB_USERNAME="custom_app_role" \
    PROD_DB_MIGRATION_USERNAME="mb_prod_migrator" \
    PROD_DB_MIGRATION_PASSWORD="SUPER_SECRET_MIGRATOR_PASS" \
    bash "$REPO_ROOT/scripts/ci-migrate.sh" prod
  log="$(cat "$MOCK_LOG")"
  assert_contains "$log" "--network mini-banking-prod-net" "attaches to prod network"
  assert_contains "$log" "flyway/flyway:12.4.0-alpine" "uses pinned Flyway 12.4.0"
  assert_contains "$log" "JAVA_TOOL_OPTIONS=-Xmx256m -Xms64m" "caps Flyway JVM heap via JAVA_TOOL_OPTIONS"
  assert_contains "$log" "-e FLYWAY_URL -e FLYWAY_USER -e FLYWAY_PASSWORD" "passes Flyway creds by env var name only"
  assert_not_contains "$log" "SUPER_SECRET_MIGRATOR_PASS" "never leaks password in argv"
  assert_not_contains "$log" "jdbc:postgresql://" "never leaks URL in argv"
  assert_contains "$log" "-d custom_prod_db" "parses DB name from PROD_DB_URL"
  assert_contains "$log" "REVOKE ALL ON TABLE public.flyway_schema_history FROM custom_app_role" "revokes flyway_schema_history from parameterized PROD_DB_USERNAME"

  # Reject invalid identifier in PROD_DB_USERNAME before executing psql
  set +e
  bad_out=$(PATH="$MOCK_BIN:$PATH" MOCK_LOG="$MOCK_LOG" \
    PROD_DB_URL="jdbc:postgresql://postgres:5432/walletledger_prod" \
    PROD_DB_USERNAME="bad;drop" \
    PROD_DB_MIGRATION_USERNAME="mb_prod_migrator" \
    PROD_DB_MIGRATION_PASSWORD="dummy" \
    bash "$REPO_ROOT/scripts/ci-migrate.sh" prod 2>&1)
  bad_rc=$?
  set -e
  [ "$bad_rc" -ne 0 ] || { echo "Expected non-zero exit for invalid PROD_DB_USERNAME"; return 1; }
  assert_contains "$bad_out" "Invalid" "reports invalid role identifier"
}

test_6_prod_deploy_dual_pointer_rotation_and_recovery_no_clobber() {
  PATH="$MOCK_BIN:$PATH" MOCK_LOG="$MOCK_LOG" \
    CI_REGISTRY=registry.gitlab.com CI_REGISTRY_USER=gitlab-ci-token CI_JOB_TOKEN=tok \
    CI_REGISTRY_IMAGE=registry.gitlab.com/lakeserl/mini-banking \
    PROD_BACKUP_DIR="$TEST_TMP/backups/prod" PROD_DEPLOY_PORT=8081 \
    PROD_POSTGRES_SUPER_PASSWORD=dummy PROD_DB_URL=jdbc:postgresql://postgres:5432/walletledger_prod \
    PROD_DB_USERNAME=mb_prod_app PROD_DB_PASSWORD=dummy \
    PROD_JWT_ISSUER_URI=https://issuer.example.test/realms/mini-banking \
    PROD_JWT_AUDIENCES=mini-banking-api \
    PROD_WITHDRAWAL_ACCOUNT_HASH_PEPPER=dummy-prod-pepper-at-least-32-bytes-0000 \
    IMAGE_TAG="v1.0.0" \
    bash "$REPO_ROOT/scripts/ci-deploy.sh" prod
  assert_eq "v1.0.0" "$(cat "$TEST_TMP/backups/prod/prod-last-known-good.tag")" "initial last-known-good"

  PATH="$MOCK_BIN:$PATH" MOCK_LOG="$MOCK_LOG" \
    CI_REGISTRY=registry.gitlab.com CI_REGISTRY_USER=gitlab-ci-token CI_JOB_TOKEN=tok \
    CI_REGISTRY_IMAGE=registry.gitlab.com/lakeserl/mini-banking \
    PROD_BACKUP_DIR="$TEST_TMP/backups/prod" PROD_DEPLOY_PORT=8081 \
    PROD_POSTGRES_SUPER_PASSWORD=dummy PROD_DB_URL=jdbc:postgresql://postgres:5432/walletledger_prod \
    PROD_DB_USERNAME=mb_prod_app PROD_DB_PASSWORD=dummy \
    PROD_JWT_ISSUER_URI=https://issuer.example.test/realms/mini-banking \
    PROD_JWT_AUDIENCES=mini-banking-api \
    PROD_WITHDRAWAL_ACCOUNT_HASH_PEPPER=dummy-prod-pepper-at-least-32-bytes-0000 \
    IMAGE_TAG="v1.1.0" \
    bash "$REPO_ROOT/scripts/ci-deploy.sh" prod
  assert_eq "v1.1.0" "$(cat "$TEST_TMP/backups/prod/prod-last-known-good.tag")" "upgraded last-known-good"
  assert_eq "v1.0.0" "$(cat "$TEST_TMP/backups/prod/prod-previous-good.tag")" "previous-good recorded"

  PATH="$MOCK_BIN:$PATH" MOCK_LOG="$MOCK_LOG" \
    CI_REGISTRY=registry.gitlab.com CI_REGISTRY_USER=gitlab-ci-token CI_JOB_TOKEN=tok \
    CI_REGISTRY_IMAGE=registry.gitlab.com/lakeserl/mini-banking \
    PROD_BACKUP_DIR="$TEST_TMP/backups/prod" PROD_DEPLOY_PORT=8081 \
    PROD_POSTGRES_SUPER_PASSWORD=dummy PROD_DB_URL=jdbc:postgresql://postgres:5432/walletledger_prod \
    PROD_DB_USERNAME=mb_prod_app PROD_DB_PASSWORD=dummy \
    PROD_JWT_ISSUER_URI=https://issuer.example.test/realms/mini-banking \
    PROD_JWT_AUDIENCES=mini-banking-api \
    PROD_WITHDRAWAL_ACCOUNT_HASH_PEPPER=dummy-prod-pepper-at-least-32-bytes-0000 \
    IMAGE_TAG="v1.1.0" \
    bash "$REPO_ROOT/scripts/ci-deploy.sh" prod
  assert_eq "v1.0.0" "$(cat "$TEST_TMP/backups/prod/prod-previous-good.tag")" "previous-good not clobbered on same-tag recovery"

  # Dev deploy prune must use exact full-line match (-Fvx), not substring match (-Fv)
  : > "$MOCK_LOG"
  MOCK_DEV_IMAGES="$(printf '%s\n%s\n%s\n%s\n%s' \
    'registry.gitlab.com/lakeserl/mini-banking:dev-abc123' \
    'registry.gitlab.com/lakeserl/mini-banking:dev-newer1' \
    'registry.gitlab.com/lakeserl/mini-banking:dev-newer2' \
    'registry.gitlab.com/lakeserl/mini-banking:dev-abc1234' \
    'registry.gitlab.com/lakeserl/mini-banking:v1.0.0')"
  PATH="$MOCK_BIN:$PATH" MOCK_LOG="$MOCK_LOG" MOCK_DEV_IMAGES="$MOCK_DEV_IMAGES" \
    CI_REGISTRY=registry.gitlab.com CI_REGISTRY_USER=gitlab-ci-token CI_JOB_TOKEN=tok \
    CI_REGISTRY_IMAGE=registry.gitlab.com/lakeserl/mini-banking \
    DEV_DEPLOY_PORT=8080 DEV_POSTGRES_SUPER_PASSWORD=dummy \
    DEV_DB_URL=jdbc:postgresql://postgres:5432/walletledger_dev \
    DEV_DB_USERNAME=mb_dev DEV_DB_PASSWORD=dummy DEV_JWT_SECRET=dummy-secret-32-bytes-minimum-0000 \
    IMAGE_TAG="dev-abc123" \
    bash "$REPO_ROOT/scripts/ci-deploy.sh" dev
  dev_log="$(cat "$MOCK_LOG")"
  assert_contains "$dev_log" "docker image rm registry.gitlab.com/lakeserl/mini-banking:dev-abc1234" "prunes substring-overlapping older dev image"
  assert_not_contains "$dev_log" "docker image rm registry.gitlab.com/lakeserl/mini-banking:dev-abc123 " "never removes active dev image"
  assert_not_contains "$dev_log" "v1.0.0" "never removes prod tags during dev prune"
}

test_7_prod_rollback_stopped_app_stops_dev_and_rolls_back_live_release() {
  printf 'v1.0.0\n' > "$TEST_TMP/backups/prod/prod-last-known-good.tag"
  printf 'v0.9.0\n' > "$TEST_TMP/backups/prod/prod-previous-good.tag"

  # Case A: prod app stopped, dev running -> stops dev and recovers v1.0.0
  out_stopped=$(PATH="$MOCK_BIN:$PATH" MOCK_LOG="$MOCK_LOG" MOCK_PROD_APP_RUNNING=0 MOCK_DEV_OTHER_RUNNING=1 MOCK_RUNNING_IMAGE="" \
    CI_REGISTRY=registry.gitlab.com CI_REGISTRY_USER=gitlab-ci-token CI_JOB_TOKEN=tok \
    CI_REGISTRY_IMAGE=registry.gitlab.com/lakeserl/mini-banking \
    PROD_BACKUP_DIR="$TEST_TMP/backups/prod" PROD_DEPLOY_PORT=8081 \
    PROD_POSTGRES_SUPER_PASSWORD=dummy PROD_DB_URL=jdbc:postgresql://postgres:5432/walletledger_prod \
    PROD_DB_USERNAME=mb_prod_app PROD_DB_PASSWORD=dummy \
    PROD_JWT_ISSUER_URI=https://issuer.example.test/realms/mini-banking \
    PROD_JWT_AUDIENCES=mini-banking-api \
    PROD_WITHDRAWAL_ACCOUNT_HASH_PEPPER=dummy-prod-pepper-at-least-32-bytes-0000 \
    bash "$REPO_ROOT/scripts/ci-rollback.sh" 2>&1)
  assert_contains "$out_stopped" "Rolling back prod to tag: v1.0.0" "recovers last-known-good when stopped"
  assert_contains "$out_stopped" "ROLLBACK_TAG" "warns about consecutive rollbacks needing ROLLBACK_TAG"
  assert_contains "$(cat "$MOCK_LOG")" "compose -p mini-banking down -t 35" "stops active dev stack before rollback"
  assert_eq "v0.9.0" "$(cat "$TEST_TMP/backups/prod/prod-previous-good.tag")" "previous-good preserved after recovery"

  # Case B: v1.0.0 is currently live with registry port + tag -> rolls back to v0.9.0
  out_live=$(PATH="$MOCK_BIN:$PATH" MOCK_LOG="$MOCK_LOG" MOCK_PROD_APP_RUNNING=1 \
    MOCK_RUNNING_IMAGE="registry.gitlab.com:5050/lakeserl/mini-banking:v1.0.0" \
    CI_REGISTRY=registry.gitlab.com CI_REGISTRY_USER=gitlab-ci-token CI_JOB_TOKEN=tok \
    CI_REGISTRY_IMAGE=registry.gitlab.com/lakeserl/mini-banking \
    PROD_BACKUP_DIR="$TEST_TMP/backups/prod" PROD_DEPLOY_PORT=8081 \
    PROD_POSTGRES_SUPER_PASSWORD=dummy PROD_DB_URL=jdbc:postgresql://postgres:5432/walletledger_prod \
    PROD_DB_USERNAME=mb_prod_app PROD_DB_PASSWORD=dummy \
    PROD_JWT_ISSUER_URI=https://issuer.example.test/realms/mini-banking \
    PROD_JWT_AUDIENCES=mini-banking-api \
    PROD_WITHDRAWAL_ACCOUNT_HASH_PEPPER=dummy-prod-pepper-at-least-32-bytes-0000 \
    bash "$REPO_ROOT/scripts/ci-rollback.sh" 2>&1)
  assert_contains "$out_live" "Rolling back prod to tag: v0.9.0" "rolls back live release with registry port to previous-good"

  # Case C: digest-only or port-only image ref (no tag) must NOT misparse digest/port as tag
  printf '5000/mini-banking\n' > "$TEST_TMP/backups/prod/prod-last-known-good.tag"
  printf 'v0.9.0\n' > "$TEST_TMP/backups/prod/prod-previous-good.tag"
  out_port=$(PATH="$MOCK_BIN:$PATH" MOCK_LOG="$MOCK_LOG" MOCK_PROD_APP_RUNNING=1 \
    MOCK_RUNNING_IMAGE="localhost:5000/mini-banking" \
    CI_REGISTRY=registry.gitlab.com CI_REGISTRY_USER=gitlab-ci-token CI_JOB_TOKEN=tok \
    CI_REGISTRY_IMAGE=registry.gitlab.com/lakeserl/mini-banking \
    PROD_BACKUP_DIR="$TEST_TMP/backups/prod" PROD_DEPLOY_PORT=8081 \
    PROD_POSTGRES_SUPER_PASSWORD=dummy PROD_DB_URL=jdbc:postgresql://postgres:5432/walletledger_prod \
    PROD_DB_USERNAME=mb_prod_app PROD_DB_PASSWORD=dummy \
    PROD_JWT_ISSUER_URI=https://issuer.example.test/realms/mini-banking \
    PROD_JWT_AUDIENCES=mini-banking-api \
    PROD_WITHDRAWAL_ACCOUNT_HASH_PEPPER=dummy-prod-pepper-at-least-32-bytes-0000 \
    bash "$REPO_ROOT/scripts/ci-rollback.sh" 2>&1)
  assert_contains "$out_port" "Rolling back prod to tag: 5000/mini-banking" "does not treat registry port as tag"

  printf 'deadbeef\n' > "$TEST_TMP/backups/prod/prod-last-known-good.tag"
  printf 'v0.9.0\n' > "$TEST_TMP/backups/prod/prod-previous-good.tag"
  out_digest=$(PATH="$MOCK_BIN:$PATH" MOCK_LOG="$MOCK_LOG" MOCK_PROD_APP_RUNNING=1 \
    MOCK_RUNNING_IMAGE="registry.gitlab.com/lakeserl/mini-banking@sha256:deadbeef" \
    CI_REGISTRY=registry.gitlab.com CI_REGISTRY_USER=gitlab-ci-token CI_JOB_TOKEN=tok \
    CI_REGISTRY_IMAGE=registry.gitlab.com/lakeserl/mini-banking \
    PROD_BACKUP_DIR="$TEST_TMP/backups/prod" PROD_DEPLOY_PORT=8081 \
    PROD_POSTGRES_SUPER_PASSWORD=dummy PROD_DB_URL=jdbc:postgresql://postgres:5432/walletledger_prod \
    PROD_DB_USERNAME=mb_prod_app PROD_DB_PASSWORD=dummy \
    PROD_JWT_ISSUER_URI=https://issuer.example.test/realms/mini-banking \
    PROD_JWT_AUDIENCES=mini-banking-api \
    PROD_WITHDRAWAL_ACCOUNT_HASH_PEPPER=dummy-prod-pepper-at-least-32-bytes-0000 \
    bash "$REPO_ROOT/scripts/ci-rollback.sh" 2>&1)
  assert_contains "$out_digest" "Rolling back prod to tag: deadbeef" "does not treat sha256 digest as tag"
}

test_8_prod_rollback_fails_cleanly_on_missing_or_empty_pointers() {
  # Missing pointer
  set +e
  out=$(PATH="$MOCK_BIN:$PATH" MOCK_LOG="$MOCK_LOG" \
    CI_REGISTRY_IMAGE=registry.gitlab.com/lakeserl/mini-banking \
    PROD_BACKUP_DIR="$TEST_TMP/backups/prod" \
    CI_COMMIT_TAG="v1.1.0-broken" \
    bash "$REPO_ROOT/scripts/ci-rollback.sh" 2>&1)
  rc=$?
  set -e
  [ "$rc" -ne 0 ] || { echo "Expected non-zero exit when pointers missing"; return 1; }
  assert_contains "$out" "ROLLBACK_TAG" "instructs operator to pass ROLLBACK_TAG"

  # 0-byte empty pointer must NOT silently fall back to CI_COMMIT_TAG
  : > "$TEST_TMP/backups/prod/prod-last-known-good.tag"
  set +e
  out_empty=$(PATH="$MOCK_BIN:$PATH" MOCK_LOG="$MOCK_LOG" \
    CI_REGISTRY_IMAGE=registry.gitlab.com/lakeserl/mini-banking \
    PROD_BACKUP_DIR="$TEST_TMP/backups/prod" \
    CI_COMMIT_TAG="v1.1.0-broken" \
    bash "$REPO_ROOT/scripts/ci-rollback.sh" 2>&1)
  rc_empty=$?
  set -e
  [ "$rc_empty" -ne 0 ] || { echo "Expected non-zero exit when pointer file is empty"; return 1; }
  assert_contains "$out_empty" "ROLLBACK_TAG" "rejects empty pointer file"

  # Reject unexpected positional CLI args (e.g. prod <backup.dump>) instead of silently ignoring them
  printf 'v1.0.0\n' > "$TEST_TMP/backups/prod/prod-last-known-good.tag"
  set +e
  out_args=$(PATH="$MOCK_BIN:$PATH" MOCK_LOG="$MOCK_LOG" \
    PROD_BACKUP_DIR="$TEST_TMP/backups/prod" \
    bash "$REPO_ROOT/scripts/ci-rollback.sh" prod /tmp/some.dump 2>&1)
  rc_args=$?
  set -e
  [ "$rc_args" -eq 2 ] || { echo "Expected exit 2 when positional args are passed to ci-rollback.sh"; return 1; }
  assert_contains "$out_args" "pg_restore" "reminds operator to run pg_restore manually"
}

test_9_gitlab_ci_and_compose_security_invariants() {
  local gl="$REPO_ROOT/.gitlab-ci.yml"
  local dev_c="$REPO_ROOT/docker-compose.dev.yml"
  local prod_c="$REPO_ROOT/docker-compose.prod.yml"
  local leg_c="$REPO_ROOT/docker-compose.yml"
  local prod_grants="$REPO_ROOT/scripts/init-prod-db-grants.sql"
  local mirror_wf="$REPO_ROOT/.github/workflows/mirror-to-gitlab.yml"
  local dockerfile="$REPO_ROOT/mini-banking/Dockerfile"

  local m2_repo="${M2_REPO:-${HOME}/.m2/repository}"
  SNAKEYAML="$(find "${m2_repo}/org/yaml/snakeyaml" -name 'snakeyaml-*.jar' ! -name '*-sources.jar' ! -name '*-javadoc.jar' 2>/dev/null | head -n 1 || true)"
  if [ -z "$SNAKEYAML" ]; then
    echo "ERROR: snakeyaml jar not found under ${m2_repo}/org/yaml/snakeyaml" >&2
    return 1
  fi

  local java_bin=""
  if [ -n "${JAVA_HOME:-}" ] && [ -x "${JAVA_HOME}/bin/java" ]; then
    java_bin="${JAVA_HOME}/bin/java"
  else
    for candidate in /usr/lib/jvm/java-21-openjdk/bin/java /usr/lib/jvm/java-21-openjdk-amd64/bin/java "$(command -v java 2>/dev/null || true)"; do
      if [ -n "$candidate" ] && [ -x "$candidate" ]; then
        java_bin="$candidate"
        break
      fi
    done
  fi
  if [ -z "$java_bin" ]; then
    echo "ERROR: no java executable found" >&2
    return 1
  fi

  cat <<'EOF' > "$TEST_TMP/VerifyCi.java"
import org.yaml.snakeyaml.Yaml;
import java.nio.file.*;
import java.util.*;
public class VerifyCi {
  @SuppressWarnings("unchecked")
  public static void main(String[] args) throws Exception {
    Map<String, Object> doc = new Yaml().load(Files.readString(Path.of(args[0])));
    for (String jobName : List.of("approve-and-backup:prod", "rollback:prod")) {
      Map<String, Object> job = (Map<String, Object>) doc.get(jobName);
      if (job.containsKey("when")) throw new IllegalStateException(jobName + " must not mix job-level when: with rules:");
      List<Map<String, Object>> rules = (List<Map<String, Object>>) job.get("rules");
      boolean hasManual = rules != null && rules.stream().anyMatch(r -> "manual".equals(r.get("when")));
      if (!hasManual) throw new IllegalStateException(jobName + " must have when: manual inside rules:");
    }
    Map<String, Object> nightly = (Map<String, Object>) doc.get("nightly:backup-prod");
    if (!List.of().equals(nightly.get("needs"))) throw new IllegalStateException("nightly:backup-prod must have needs: []");
    for (String nonSecretJob : List.of("test:dev", "test:prod", "build:dev", "build:prod")) {
      Map<String, Object> nj = (Map<String, Object>) doc.get(nonSecretJob);
      if (nj.containsKey("environment")) throw new IllegalStateException(nonSecretJob + " must not expose env secrets via environment:");
    }
    for (int i = 1; i < args.length; i++) {
      String composePath = args[i];
      Map<String, Object> compose = new Yaml().load(Files.readString(Path.of(composePath)));
      Map<String, Object> services = (Map<String, Object>) compose.get("services");
      Map<String, Object> kafka = services == null ? null : (Map<String, Object>) services.get("kafka");
      if (kafka == null) throw new IllegalStateException(composePath + " missing services.kafka");
      Object envObj = kafka.get("environment");
      String logDirs = null;
      if (envObj instanceof Map<?, ?> envMap) {
        Object val = envMap.get("KAFKA_LOG_DIRS");
        if (val != null) logDirs = val.toString();
      } else if (envObj instanceof List<?> envList) {
        for (Object item : envList) {
          String s = String.valueOf(item);
          if (s.startsWith("KAFKA_LOG_DIRS=")) {
            logDirs = s.substring("KAFKA_LOG_DIRS=".length());
          }
        }
      }
      if (!"/var/lib/kafka/data".equals(logDirs)) {
        throw new IllegalStateException(composePath + " must set services.kafka.environment.KAFKA_LOG_DIRS=/var/lib/kafka/data (found=" + logDirs + ")");
      }
      List<?> volumes = (List<?>) kafka.get("volumes");
      boolean hasWritableMount = volumes != null && volumes.stream()
          .map(String::valueOf)
          .anyMatch(v -> v.matches("^[A-Za-z0-9._-]+:/var/lib/kafka/data(:rw)?$"));
      if (!hasWritableMount) {
        throw new IllegalStateException(composePath + " must mount a writable named volume at /var/lib/kafka/data");
      }
    }
    System.out.println("CI_YAML_INVARIANTS_OK");
  }
}
EOF
  "$java_bin" -cp "$SNAKEYAML" "$TEST_TMP/VerifyCi.java" "$gl" "$dev_c" "$prod_c" "$leg_c"

  assert_contains "$(cat "$gl")" 'if ! "${JAVA_HOME:-/nonexistent}/bin/java" -version' "java21_setup checks actual java version of JAVA_HOME"
  assert_contains "$(cat "$prod_c")" "- SPRING_SECURITY_OAUTH2_RESOURCESERVER_JWT_JWK_SET_URI" "prod compose forwards optional JWK_SET_URI"
  assert_contains "$(cat "$prod_c")" 'WITHDRAWAL_ACCOUNT_HASH_PEPPER=${WITHDRAWAL_ACCOUNT_HASH_PEPPER:?' "prod compose requires WITHDRAWAL_ACCOUNT_HASH_PEPPER"
  assert_contains "$(cat "$gl")" "WITHDRAWAL_ACCOUNT_HASH_PEPPER=" "gitlab test:prod passes WITHDRAWAL_ACCOUNT_HASH_PEPPER to compose config"
  assert_contains "$(cat "$REPO_ROOT/scripts/ci-deploy.sh")" 'PROD_WITHDRAWAL_ACCOUNT_HASH_PEPPER:?' "ci-deploy.sh requires PROD_WITHDRAWAL_ACCOUNT_HASH_PEPPER"
  assert_contains "$(cat "$REPO_ROOT/scripts/ci-deploy.sh")" 'PROD_JWT_AUDIENCES:?' "ci-deploy.sh requires PROD_JWT_AUDIENCES"
  assert_contains "$(cat "$REPO_ROOT/scripts/ci-backup.sh")" 'PROD_WITHDRAWAL_ACCOUNT_HASH_PEPPER:-backup-unused' "ci-backup.sh uses <32-byte placeholder when pepper unset"
  assert_contains "$(cat "$REPO_ROOT/scripts/ci-backup.sh")" 'PROD_JWT_AUDIENCES:-backup-unused' "ci-backup.sh sets placeholder PROD_JWT_AUDIENCES"
  assert_contains "$(cat "$prod_c")" 'PROD_JWT_AUDIENCES:?' "prod compose requires PROD_JWT_AUDIENCES"
  assert_contains "$(cat "$gl")" "PROD_JWT_AUDIENCES=" "gitlab test:prod passes PROD_JWT_AUDIENCES to compose config"
  assert_contains "$(cat "$REPO_ROOT/.env.example")" "PROD_JWT_AUDIENCES=" ".env.example documents PROD_JWT_AUDIENCES"
  assert_contains "$(cat "$gl")" "github-status:pending" "gitlab-ci reports pending status at pipeline start"
  assert_contains "$(cat "$gl")" "github-status:success" "gitlab-ci reports success status on pipeline pass"
  assert_contains "$(cat "$gl")" "github-status:failure" "gitlab-ci reports failure status on pipeline fail"
  assert_contains "$(cat "$leg_c")" '"127.0.0.1:5410:5432"' "legacy docker-compose.yml binds loopback 127.0.0.1"
  assert_contains "$(cat "$prod_grants")" "to_regclass('public.flyway_schema_history')" "init-prod-db-grants.sql guards flyway_schema_history on re-run"
  assert_contains "$(cat "$prod_grants")" "REVOKE ALL ON TABLE public.flyway_schema_history FROM mb_prod_app" "init-prod-db-grants.sql revokes flyway_schema_history from mb_prod_app"
  assert_contains "$(cat "$mirror_wf")" "persist-credentials: false" "mirror workflow disables checkout credential persistence"
  assert_contains "$(cat "$mirror_wf")" '"${GITHUB_REF}:${GITHUB_REF}"' "mirror workflow preserves annotated tag objects"
  assert_contains "$(cat "$dockerfile")" "apk add --no-cache wget" "Dockerfile installs GNU wget on Alpine builder for mvnw --quiet"
}

test_10_dev_backup_quiesces_dev_app_and_parses_custom_db_name() {
  PATH="$MOCK_BIN:$PATH" MOCK_LOG="$MOCK_LOG" MOCK_DEV_APP_RUNNING=1 \
    DEV_BACKUP_DIR="$TEST_TMP/backups/dev" \
    DEV_POSTGRES_SUPER_USER=lakeserl DEV_POSTGRES_SUPER_PASSWORD=dummy \
    DEV_DB_URL="jdbc:postgresql://postgres:5432/custom_dev_db?sslmode=disable" \
    DEV_DB_USERNAME=mb_dev DEV_DB_PASSWORD=dummy DEV_JWT_SECRET=dummy-secret-32-bytes-minimum-0000 \
    bash "$REPO_ROOT/scripts/ci-backup.sh" dev
  log="$(cat "$MOCK_LOG")"
  assert_contains "$log" "docker-compose.dev.yml stop -t 35 app" "quiesces running dev app before backup/migrate"
  assert_contains "$log" "pg_dump -Fc -U lakeserl -d custom_dev_db" "parses DB name from DEV_DB_URL"
  up_line="$(grep -n "docker-compose.dev.yml up -d --wait postgres" "$MOCK_LOG" | head -n1 | cut -d: -f1)"
  psql_line="$(grep -n "psql -U lakeserl -d postgres" "$MOCK_LOG" | head -n1 | cut -d: -f1)"
  stop_line="$(grep -n "docker-compose.dev.yml stop -t 35 app" "$MOCK_LOG" | head -n1 | cut -d: -f1)"
  dump_line="$(grep -n "pg_dump -Fc -U lakeserl -d custom_dev_db" "$MOCK_LOG" | head -n1 | cut -d: -f1)"
  [ -n "$up_line" ] && [ -n "$psql_line" ] && [ -n "$stop_line" ] && [ -n "$dump_line" ] \
    && [ "$up_line" -lt "$psql_line" ] && [ "$psql_line" -lt "$stop_line" ] && [ "$stop_line" -lt "$dump_line" ] \
    || { echo "Expected up postgres < db_exists < stop app < pg_dump"; return 1; }

  # Reject invalid DB name in DEV_DB_URL before executing psql/pg_dump
  set +e
  bad_out=$(PATH="$MOCK_BIN:$PATH" MOCK_LOG="$MOCK_LOG" \
    DEV_BACKUP_DIR="$TEST_TMP/backups/dev" \
    DEV_POSTGRES_SUPER_USER=lakeserl DEV_POSTGRES_SUPER_PASSWORD=dummy \
    DEV_DB_URL="jdbc:postgresql://postgres:5432/bad;drop" \
    DEV_DB_USERNAME=mb_dev DEV_DB_PASSWORD=dummy DEV_JWT_SECRET=dummy-secret-32-bytes-minimum-0000 \
    bash "$REPO_ROOT/scripts/ci-backup.sh" dev 2>&1)
  bad_rc=$?
  set -e
  [ "$bad_rc" -ne 0 ] || { echo "Expected non-zero exit for invalid DB name in DEV_DB_URL"; return 1; }
  assert_contains "$bad_out" "Invalid" "reports invalid database identifier"
}

test_11_deploy_enforces_single_stack_exclusivity_and_ps_a_diagnostics() {
  # Case A: deploy:dev blocked when prod stack is running without ALLOW_DEV_STOP_PROD=true
  set +e
  out_blocked=$(PATH="$MOCK_BIN:$PATH" MOCK_LOG="$MOCK_LOG" MOCK_PROD_OTHER_RUNNING=1 \
    CI_REGISTRY_IMAGE=registry.gitlab.com/lakeserl/mini-banking \
    DEV_DEPLOY_PORT=8080 DEV_POSTGRES_SUPER_PASSWORD=dummy \
    DEV_DB_URL=jdbc:postgresql://postgres:5432/walletledger_dev \
    DEV_DB_USERNAME=mb_dev DEV_DB_PASSWORD=dummy DEV_JWT_SECRET=dummy-secret-32-bytes-minimum-0000 \
    IMAGE_TAG="dev-abc123" \
    bash "$REPO_ROOT/scripts/ci-deploy.sh" dev 2>&1)
  rc_blocked=$?
  set -e
  [ "$rc_blocked" -ne 0 ] || { echo "Expected deploy:dev to fail when prod is running"; return 1; }
  assert_contains "$out_blocked" "docker compose -p mini-banking-prod down -t 35" "prints actionable prod stop hint"
  assert_not_contains "$(cat "$MOCK_LOG")" "up -d" "must not start dev stack while prod runs"

  # Case B: deploy:dev stops prod when ALLOW_DEV_STOP_PROD=true
  : > "$MOCK_LOG"
  PATH="$MOCK_BIN:$PATH" MOCK_LOG="$MOCK_LOG" MOCK_PROD_OTHER_RUNNING=1 ALLOW_DEV_STOP_PROD=true \
    CI_REGISTRY_IMAGE=registry.gitlab.com/lakeserl/mini-banking \
    DEV_DEPLOY_PORT=8080 DEV_POSTGRES_SUPER_PASSWORD=dummy \
    DEV_DB_URL=jdbc:postgresql://postgres:5432/walletledger_dev \
    DEV_DB_USERNAME=mb_dev DEV_DB_PASSWORD=dummy DEV_JWT_SECRET=dummy-secret-32-bytes-minimum-0000 \
    IMAGE_TAG="dev-abc123" \
    bash "$REPO_ROOT/scripts/ci-deploy.sh" dev >/dev/null
  down_line="$(grep -n "compose -p mini-banking-prod down -t 35" "$MOCK_LOG" | head -n1 | cut -d: -f1)"
  up_line="$(grep -n "docker-compose.dev.yml up -d" "$MOCK_LOG" | head -n1 | cut -d: -f1)"
  [ -n "$down_line" ] && [ "$down_line" -lt "$up_line" ] || { echo "Expected prod down before dev up"; return 1; }

  # Case C: deploy:prod stops active dev before up -d
  : > "$MOCK_LOG"
  PATH="$MOCK_BIN:$PATH" MOCK_LOG="$MOCK_LOG" MOCK_DEV_OTHER_RUNNING=1 \
    CI_REGISTRY_IMAGE=registry.gitlab.com/lakeserl/mini-banking \
    PROD_BACKUP_DIR="$TEST_TMP/backups/prod" PROD_DEPLOY_PORT=8081 \
    PROD_POSTGRES_SUPER_PASSWORD=dummy PROD_DB_URL=jdbc:postgresql://postgres:5432/walletledger_prod \
    PROD_DB_USERNAME=mb_prod_app PROD_DB_PASSWORD=dummy \
    PROD_JWT_ISSUER_URI=https://issuer.example.test/realms/mini-banking \
    PROD_JWT_AUDIENCES=mini-banking-api \
    PROD_WITHDRAWAL_ACCOUNT_HASH_PEPPER=dummy-prod-pepper-at-least-32-bytes-0000 \
    IMAGE_TAG="v1.0.0" \
    bash "$REPO_ROOT/scripts/ci-deploy.sh" prod >/dev/null
  p_down_line="$(grep -n "compose -p mini-banking down -t 35" "$MOCK_LOG" | head -n1 | cut -d: -f1)"
  p_up_line="$(grep -n "docker-compose.prod.yml up -d" "$MOCK_LOG" | head -n1 | cut -d: -f1)"
  [ -n "$p_down_line" ] && [ "$p_down_line" -lt "$p_up_line" ] || { echo "Expected dev down before prod up"; return 1; }

  # Case D: readiness timeout inspects exited container using ps -a -q app
  : > "$MOCK_LOG"
  set +e
  PATH="$MOCK_BIN:$PATH" MOCK_LOG="$MOCK_LOG" MOCK_CURL_FAIL=1 MOCK_DEV_APP_RUNNING=0 MOCK_DEV_APP_EXITED=1 \
    READINESS_TIMEOUT_SECONDS=0 \
    CI_REGISTRY_IMAGE=registry.gitlab.com/lakeserl/mini-banking \
    DEV_DEPLOY_PORT=8080 DEV_POSTGRES_SUPER_PASSWORD=dummy \
    DEV_DB_URL=jdbc:postgresql://postgres:5432/walletledger_dev \
    DEV_DB_USERNAME=mb_dev DEV_DB_PASSWORD=dummy DEV_JWT_SECRET=dummy-secret-32-bytes-minimum-0000 \
    IMAGE_TAG="dev-abc123" \
    bash "$REPO_ROOT/scripts/ci-deploy.sh" dev >/dev/null 2>&1
  rc_timeout=$?
  set -e
  [ "$rc_timeout" -ne 0 ] || { echo "Expected non-zero exit on readiness timeout"; return 1; }
  diag_log="$(cat "$MOCK_LOG")"
  assert_contains "$diag_log" "docker-compose.dev.yml ps -a -q app" "queries exited/created app containers with ps -a -q"
  assert_contains "$diag_log" "dev-app-exited-cid" "inspects exited app container for ExitCode/OOMKilled"
}

test_12_backup_and_rollback_fail_loudly_when_docker_compose_ps_errors() {
  # prod --online backup must NOT silently skip when docker compose ps fails
  set +e
  out_online=$(PATH="$MOCK_BIN:$PATH" MOCK_LOG="$MOCK_LOG" MOCK_COMPOSE_PS_FAIL=1 \
    PROD_BACKUP_DIR="$TEST_TMP/backups/prod" \
    PROD_POSTGRES_SUPER_USER=postgres PROD_POSTGRES_SUPER_PASSWORD=dummy \
    PROD_DB_URL=jdbc:postgresql://postgres:5432/walletledger_prod \
    PROD_DB_USERNAME=mb_prod_app PROD_DB_PASSWORD=dummy \
    PROD_JWT_ISSUER_URI=https://issuer.example.test/realms/mini-banking \
    IMAGE_REF=registry.example/mini-banking:v1.0.0 \
    bash "$REPO_ROOT/scripts/ci-backup.sh" prod --online 2>&1)
  rc_online=$?
  set -e
  [ "$rc_online" -ne 0 ] || { echo "Expected non-zero exit on docker compose ps failure during online backup"; return 1; }
  assert_not_contains "$out_online" "Skipping online prod backup" "must not report false-green skip on daemon error"

  # rollback must NOT ignore docker compose ps errors
  printf 'v1.0.0\n' > "$TEST_TMP/backups/prod/prod-last-known-good.tag"
  set +e
  out_rb=$(PATH="$MOCK_BIN:$PATH" MOCK_LOG="$MOCK_LOG" MOCK_COMPOSE_PS_FAIL=1 \
    CI_REGISTRY_IMAGE=registry.gitlab.com/lakeserl/mini-banking \
    PROD_BACKUP_DIR="$TEST_TMP/backups/prod" PROD_DEPLOY_PORT=8081 \
    PROD_POSTGRES_SUPER_PASSWORD=dummy PROD_DB_URL=jdbc:postgresql://postgres:5432/walletledger_prod \
    PROD_DB_USERNAME=mb_prod_app PROD_DB_PASSWORD=dummy \
    PROD_JWT_ISSUER_URI=https://issuer.example.test/realms/mini-banking \
    PROD_JWT_AUDIENCES=mini-banking-api \
    PROD_WITHDRAWAL_ACCOUNT_HASH_PEPPER=dummy-prod-pepper-at-least-32-bytes-0000 \
    bash "$REPO_ROOT/scripts/ci-rollback.sh" 2>&1)
  rc_rb=$?
  set -e
  [ "$rc_rb" -ne 0 ] || { echo "Expected non-zero exit on docker compose ps failure during rollback"; return 1; }
  assert_contains "$out_rb" "Cannot connect to the Docker daemon" "surfaces real docker daemon error"
}

test_13_backup_db_exists_check_and_failure_recovery() {
  # Case A: uninitialized DB (db_exists != 1) must NEVER stop running app or call pg_dump
  set +e
  out_uninit=$(PATH="$MOCK_BIN:$PATH" MOCK_LOG="$MOCK_LOG" MOCK_PROD_APP_RUNNING=1 MOCK_DB_EXISTS=0 \
    PROD_BACKUP_DIR="$TEST_TMP/backups/prod" \
    PROD_POSTGRES_SUPER_USER=postgres PROD_POSTGRES_SUPER_PASSWORD=dummy \
    PROD_DB_URL=jdbc:postgresql://postgres:5432/walletledger_prod \
    PROD_DB_USERNAME=mb_prod_app PROD_DB_PASSWORD=dummy \
    PROD_JWT_ISSUER_URI=https://issuer.example.test/realms/mini-banking \
    IMAGE_REF=registry.example/mini-banking:v1.0.0 \
    bash "$REPO_ROOT/scripts/ci-backup.sh" prod 2>&1)
  rc_uninit=$?
  set -e
  [ "$rc_uninit" -ne 0 ] || { echo "Expected non-zero exit when DB is uninitialized"; return 1; }
  assert_contains "$out_uninit" "is not initialized yet" "reports uninitialized DB"
  assert_not_contains "$(cat "$MOCK_LOG")" "stop -t 35 app" "must not stop app when DB is uninitialized"
  assert_not_contains "$(cat "$MOCK_LOG")" "pg_dump" "must not run pg_dump when DB is uninitialized"

  # Case B: pg_dump failure deletes .tmp and restarts previously stopped prod app via docker start
  : > "$MOCK_LOG"
  set +e
  PATH="$MOCK_BIN:$PATH" MOCK_LOG="$MOCK_LOG" MOCK_PROD_APP_RUNNING=1 MOCK_PG_DUMP_FAIL=1 \
    PROD_BACKUP_DIR="$TEST_TMP/backups/prod" \
    PROD_POSTGRES_SUPER_USER=postgres PROD_POSTGRES_SUPER_PASSWORD=dummy \
    PROD_DB_URL=jdbc:postgresql://postgres:5432/walletledger_prod \
    PROD_DB_USERNAME=mb_prod_app PROD_DB_PASSWORD=dummy \
    PROD_JWT_ISSUER_URI=https://issuer.example.test/realms/mini-banking \
    IMAGE_REF=registry.example/mini-banking:v1.0.0 \
    bash "$REPO_ROOT/scripts/ci-backup.sh" prod >/dev/null 2>&1
  rc_dump=$?
  set -e
  [ "$rc_dump" -ne 0 ] || { echo "Expected non-zero exit on pg_dump failure"; return 1; }
  assert_contains "$(cat "$MOCK_LOG")" "docker start prod-app-cid" "restarts stopped prod app container on pg_dump failure"
  assert_not_contains "$(cat "$MOCK_LOG")" "up -d app" "must not use docker compose up -d app on failure"
  [ -z "$(find "$TEST_TMP/backups/prod" -name '*.tmp' 2>/dev/null)" ] || { echo "Expected .tmp file cleaned up"; return 1; }

  # Case C: pg_restore verification failure deletes .tmp and restarts previously stopped dev app
  : > "$MOCK_LOG"
  set +e
  PATH="$MOCK_BIN:$PATH" MOCK_LOG="$MOCK_LOG" MOCK_DEV_APP_RUNNING=1 MOCK_PG_RESTORE_FAIL=1 \
    DEV_BACKUP_DIR="$TEST_TMP/backups/dev" \
    DEV_POSTGRES_SUPER_USER=lakeserl DEV_POSTGRES_SUPER_PASSWORD=dummy \
    DEV_DB_URL=jdbc:postgresql://postgres:5432/walletledger_dev \
    DEV_DB_USERNAME=mb_dev DEV_DB_PASSWORD=dummy DEV_JWT_SECRET=dummy-secret-32-bytes-minimum-0000 \
    bash "$REPO_ROOT/scripts/ci-backup.sh" dev >/dev/null 2>&1
  rc_restore=$?
  set -e
  [ "$rc_restore" -ne 0 ] || { echo "Expected non-zero exit on pg_restore verification failure"; return 1; }
  assert_contains "$(cat "$MOCK_LOG")" "docker start dev-app-cid" "restarts stopped dev app container on pg_restore failure"
  [ -z "$(find "$TEST_TMP/backups/dev" -name '*.tmp' 2>/dev/null)" ] || { echo "Expected dev .tmp file cleaned up"; return 1; }

  # Case D: backup success intentionally leaves prod app stopped for migrate
  : > "$MOCK_LOG"
  PATH="$MOCK_BIN:$PATH" MOCK_LOG="$MOCK_LOG" MOCK_PROD_APP_RUNNING=1 \
    PROD_BACKUP_DIR="$TEST_TMP/backups/prod" \
    PROD_POSTGRES_SUPER_USER=postgres PROD_POSTGRES_SUPER_PASSWORD=dummy \
    PROD_DB_URL=jdbc:postgresql://postgres:5432/walletledger_prod \
    PROD_DB_USERNAME=mb_prod_app PROD_DB_PASSWORD=dummy \
    PROD_JWT_ISSUER_URI=https://issuer.example.test/realms/mini-banking \
    IMAGE_REF=registry.example/mini-banking:v1.0.0 \
    bash "$REPO_ROOT/scripts/ci-backup.sh" prod >/dev/null
  assert_contains "$(cat "$MOCK_LOG")" "stop -t 35 app" "stops prod app before dump"
  assert_not_contains "$(cat "$MOCK_LOG")" "docker start prod-app-cid" "leaves prod app stopped on backup success"
}

test_14_deploy_prod_negative_missing_required_security_vars() {
  # Missing PROD_WITHDRAWAL_ACCOUNT_HASH_PEPPER
  set +e
  out_no_pepper=$(PATH="$MOCK_BIN:$PATH" MOCK_LOG="$MOCK_LOG" \
    CI_REGISTRY=registry.gitlab.com CI_REGISTRY_USER=gitlab-ci-token CI_JOB_TOKEN=tok \
    CI_REGISTRY_IMAGE=registry.gitlab.com/lakeserl/mini-banking \
    PROD_BACKUP_DIR="$TEST_TMP/backups/prod" PROD_DEPLOY_PORT=8081 \
    PROD_POSTGRES_SUPER_PASSWORD=dummy PROD_DB_URL=jdbc:postgresql://postgres:5432/walletledger_prod \
    PROD_DB_USERNAME=mb_prod_app PROD_DB_PASSWORD=dummy \
    PROD_JWT_ISSUER_URI=https://issuer.example.test/realms/mini-banking \
    PROD_JWT_AUDIENCES=mini-banking-api \
    IMAGE_TAG="v1.0.0" \
    bash "$REPO_ROOT/scripts/ci-deploy.sh" prod 2>&1)
  rc_no_pepper=$?
  set -e
  [ "$rc_no_pepper" -ne 0 ] || { echo "Expected failure when PROD_WITHDRAWAL_ACCOUNT_HASH_PEPPER is missing"; return 1; }
  assert_contains "$out_no_pepper" "PROD_WITHDRAWAL_ACCOUNT_HASH_PEPPER" "mentions missing pepper var"
  assert_not_contains "$(cat "$MOCK_LOG")" "up -d" "must not run up -d without pepper"

  # Missing PROD_JWT_AUDIENCES
  : > "$MOCK_LOG"
  set +e
  out_no_aud=$(PATH="$MOCK_BIN:$PATH" MOCK_LOG="$MOCK_LOG" \
    CI_REGISTRY=registry.gitlab.com CI_REGISTRY_USER=gitlab-ci-token CI_JOB_TOKEN=tok \
    CI_REGISTRY_IMAGE=registry.gitlab.com/lakeserl/mini-banking \
    PROD_BACKUP_DIR="$TEST_TMP/backups/prod" PROD_DEPLOY_PORT=8081 \
    PROD_POSTGRES_SUPER_PASSWORD=dummy PROD_DB_URL=jdbc:postgresql://postgres:5432/walletledger_prod \
    PROD_DB_USERNAME=mb_prod_app PROD_DB_PASSWORD=dummy \
    PROD_JWT_ISSUER_URI=https://issuer.example.test/realms/mini-banking \
    PROD_WITHDRAWAL_ACCOUNT_HASH_PEPPER=dummy-prod-pepper-at-least-32-bytes-0000 \
    IMAGE_TAG="v1.0.0" \
    bash "$REPO_ROOT/scripts/ci-deploy.sh" prod 2>&1)
  rc_no_aud=$?
  set -e
  [ "$rc_no_aud" -ne 0 ] || { echo "Expected failure when PROD_JWT_AUDIENCES is missing"; return 1; }
  assert_contains "$out_no_aud" "PROD_JWT_AUDIENCES" "mentions missing audiences var"
  assert_not_contains "$(cat "$MOCK_LOG")" "up -d" "must not run up -d without audiences"
}

test_15_github_status_reporter_behavior_and_token_redaction() {
  # Case A: missing GITHUB_STATUS_TOKEN skips cleanly without calling curl
  : > "$MOCK_LOG"
  out_skip=$(PATH="$MOCK_BIN:$PATH" MOCK_LOG="$MOCK_LOG" \
    GITHUB_STATUS_TOKEN="" \
    CI_COMMIT_SHA="0123456789abcdef0123456789abcdef01234567" \
    CI_PIPELINE_URL="https://gitlab.example.test/pipe/1" \
    bash "$REPO_ROOT/scripts/ci-github-status.sh" success 2>&1)
  assert_contains "$out_skip" "skipping" "skips cleanly when token unset"

  # Case B: invalid state rejected
  set +e
  PATH="$MOCK_BIN:$PATH" GITHUB_STATUS_TOKEN="ghp_super_secret_token_value" \
    CI_COMMIT_SHA="0123456789abcdef0123456789abcdef01234567" \
    bash "$REPO_ROOT/scripts/ci-github-status.sh" invalid_state >/dev/null 2>&1
  rc_bad=$?
  set -e
  [ "$rc_bad" -ne 0 ] || { echo "Expected non-zero exit for invalid GitHub status state"; return 1; }

  # Case C: valid call sends payload to GitHub Status API via curl without exposing token in argv
  cat <<'EOF' > "$MOCK_BIN/curl"
#!/usr/bin/env bash
printf 'curl %s\n' "$*" >> "$MOCK_LOG"
while [ $# -gt 0 ]; do
  case "$1" in
    -K|--config)
      cat "$2" >> "$MOCK_LOG"
      shift 2
      ;;
    -d|--data)
      printf 'DATA=%s\n' "$2" >> "$MOCK_LOG"
      shift 2
      ;;
    *)
      shift
      ;;
  esac
done
printf '{"state":"success"}\n'
EOF
  chmod +x "$MOCK_BIN/curl"

  : > "$MOCK_LOG"
  PATH="$MOCK_BIN:$PATH" MOCK_LOG="$MOCK_LOG" \
    GITHUB_STATUS_TOKEN="ghp_super_secret_token_value" \
    GITHUB_REPO="Lakeserl/Mini-Banking" \
    CI_COMMIT_SHA="0123456789abcdef0123456789abcdef01234567" \
    CI_PIPELINE_URL="https://gitlab.example.test/pipe/42" \
    bash "$REPO_ROOT/scripts/ci-github-status.sh" success >/dev/null

  curl_line="$(grep '^curl ' "$MOCK_LOG" | head -n1)"
  assert_not_contains "$curl_line" "ghp_super_secret_token_value" "must not leak token in curl argv"
  log_full="$(cat "$MOCK_LOG")"
  assert_contains "$log_full" "https://api.github.com/repos/Lakeserl/Mini-Banking/statuses/0123456789abcdef0123456789abcdef01234567" "posts to GitHub commit status endpoint"
  assert_contains "$log_full" '"state":"success"' "sends success state"
  assert_contains "$log_full" '"context":"gitlab/ci-pipeline"' "uses fixed context for branch protection"
}

run_case "1. dev backup fails fast when prod containers running (no prod vars)" test_1_dev_backup_blocked_when_prod_containers_running_without_prod_env_vars
run_case "2. backup fails fast when disk < 2048 MB" test_2_backup_fails_when_disk_below_2048mb
run_case "3. prod backup stops dev via -p, quiesces prod, verifies & rotates" test_3_prod_backup_stops_dev_without_dev_vars_quiesces_prod_verifies_and_rotates
run_case "4. prod --online backup skips when dev containers active" test_4_prod_online_backup_skips_when_dev_containers_active
run_case "5. prod migrate uses env-only + JAVA_TOOL_OPTIONS & revokes flyway history" test_5_prod_migrate_uses_env_only_java_tool_options_and_revokes_flyway_history
run_case "6. prod deploy dual-pointer rotation, no-clobber & dev exact-line prune" test_6_prod_deploy_dual_pointer_rotation_and_recovery_no_clobber
run_case "7. prod rollback stops dev, handles port/digest images & rolls back live release" test_7_prod_rollback_stopped_app_stops_dev_and_rolls_back_live_release
run_case "8. prod rollback fails cleanly on missing or 0-byte pointers" test_8_prod_rollback_fails_cleanly_on_missing_or_empty_pointers
run_case "9. gitlab-ci, mirror workflow, Dockerfile, grants & compose security invariants" test_9_gitlab_ci_and_compose_security_invariants
run_case "10. dev backup quiesces dev app & parses/validates DB name from URL" test_10_dev_backup_quiesces_dev_app_and_parses_custom_db_name
run_case "11. deploy enforces single-stack exclusivity & ps -a readiness diagnostics" test_11_deploy_enforces_single_stack_exclusivity_and_ps_a_diagnostics
run_case "12. backup and rollback fail loudly on docker compose ps errors" test_12_backup_and_rollback_fail_loudly_when_docker_compose_ps_errors
run_case "13. backup checks db_exists before stopping app and recovers stopped app on failure" test_13_backup_db_exists_check_and_failure_recovery
run_case "14. prod deploy fails fast when pepper or JWT audiences are missing" test_14_deploy_prod_negative_missing_required_security_vars
run_case "15. github status reporter posts without leaking token and skips when unset" test_15_github_status_reporter_behavior_and_token_redaction

echo "=== Summary: $PASS_COUNT passed, $FAIL_COUNT failed ==="
[ "$FAIL_COUNT" -eq 0 ]
