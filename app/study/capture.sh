#!/usr/bin/env bash
# Runs only on a disposable GitHub-hosted emulator. No application data is exported.
set -Eeuo pipefail
test "${GITHUB_ACTIONS:-}" = true
[[ "$(adb get-serialno)" == emulator-* ]]
trap 'echo "::error::Capture failed on line $LINENO (${version:-prepare} ${width:-0} ${theme:-unknown})"' ERR
base=e229f97f29dccf83e7acd6222676c4f2e020cefc
test "$(git rev-parse HEAD)" = "$GITHUB_SHA"
old="$RUNNER_TEMP/baseline"
mkdir -p "$old"
git archive "$base" | tar -x -C "$old"
dir=java/ru/tegasae/tickets
cp "app/src/sharedTest/$dir/Journey.kt" "$old/app/src/sharedTest/$dir/"
results="$PWD/review"
pkg=ru.tegasae.tickets.sandbox
collect() {
    local version="$1" width="$2" scale="$3" selector="$4" theme="$5"
    echo "Starting $version $width"
    local out="$results/$version/$theme/$width"
    mkdir -p "$out"
    adb shell cmd uimode night "$theme"
    adb shell wm density 320
    adb shell wm size "$((2 * width))x1520"
    adb shell settings put system font_scale "$scale"
    adb shell settings put secure show_ime_with_hard_keyboard 1
    adb shell input keyevent 82
    sleep 3
    adb shell pm clear "$pkg" >/dev/null
    adb shell am instrument -w -e review synthetic -e class "ru.tegasae.tickets.PhoneJourney$selector" \
        "$pkg.test/androidx.test.runner.AndroidJUnitRunner" | tee "$RUNNER_TEMP/study.txt"
    local file
    for file in $(adb shell run-as "$pkg" ls files/review | tr -d '\r'); do
        [[ "$file" =~ ^[a-z-]+\.(png|txt|csv)$ ]] || continue
        adb exec-out run-as "$pkg" cat "files/review/$file" >"$out/$file"
    done
    echo "Captured $version $width $theme $(ls "$out")"
    if ! grep -q 'OK (' "$RUNNER_TEMP/study.txt"; then
        echo "::error::$version $width $theme instrumentation failed"
        grep -Eo '(Journey|PhoneJourney)\.kt:[0-9]+' "$RUNNER_TEMP/study.txt" | while read -r loc; do echo "::error::$version $width $loc"; done
        exit 1
    fi
    if test "$width" = 360; then
        echo "::notice::$version night=$theme $(cat "$out/search.txt") $(tail -1 "$out/field.csv") $(tail -1 "$out/duty.csv") $(cat "$out/field-frames.txt") $(cat "$out/duty-frames.txt") PNG=$(find "$out" -name '*.png' | wc -l)"
    fi
    for info in "$out"/*.txt; do
        [[ "$info" == *-frames.txt ]] && continue
        grep -q "widthDp=$width fontScale=$scale .*theme=$theme " "$info"
    done
    if test "$width" = 360; then
        grep -q 'ime=true' "$out/search.txt"
        for f in list profile card search confirmed-refresh-failed; do test -s "$out/$f.png"; done
    else
        test -s "$out/compact-list.png"
        test -s "$out/compact-card.png"
        echo "::notice::$version compact night=$theme $(cat "$out/compact-card.txt")"
    fi
}
failed=0
for version in before after; do
    tree="$PWD"
    if test "$version" = before; then tree="$old"; fi
    cp app/study/PhoneJourney.kt "$tree/app/src/androidTest/$dir/"
    (cd "$tree"; ./gradlew assembleDebug assembleDebugAndroidTest)
    adb install -r -t "$tree/app/build/outputs/apk/debug/app-debug.apk"
    adb install -r -t "$tree/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk"
    for theme in no yes; do
        # Keep the other configurations even when one fails. Preserve a failing job status.
        for width in 360 320; do
            set +e
            (
                set -e
                if test "$width" = 360; then
                    collect "$version" 360 1.0 "" "$theme"
                else
                    collect "$version" 320 2.0 "#fieldEngineer" "$theme"
                fi
            )
            status=$?
            set -e
            if (( status != 0 )); then failed=1; fi
        done
    done
done
exit "$failed"
