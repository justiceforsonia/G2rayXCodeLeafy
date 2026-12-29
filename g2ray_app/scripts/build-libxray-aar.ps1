param(
    [string]$OutputDir = "$PSScriptRoot\..\app\libs",
    [string]$WorkDir = "$PSScriptRoot\..\build\native-bundle\libxray-src",
    [string]$NdkVersion = "28.2.13676358",
    [string]$LibXrayRef = "80263da83e96b2972455b0a94b13ee1a10e51391",
    [string]$GoVersion = "go1.26.10",
    [string]$GomobileVersion = "v0.0.0-20260611195102-4dd8f1dbf5d2",
    [string]$XrayCoreRef = "5ca6f4b7d4dc20a881d4330e498892697627ec0c"
)

$ErrorActionPreference = "Stop"
. (Join-Path $PSScriptRoot "native-build-workspace.ps1")
$AndroidControllerPatch = Join-Path $PSScriptRoot "patches\libxray-android-controller.patch"
$XrayObserverPatch = Join-Path $PSScriptRoot "patches\xray-observer-detached-snapshot.patch"
$XrayXhttpPatch = Join-Path $PSScriptRoot "patches\xray-xhttp-upstream-races-5ca.patch"
$XrayXhttpClosePatch = Join-Path $PSScriptRoot "patches\xray-xhttp-close-error-5ca.patch"
$XrayXhttpTests = Join-Path $PSScriptRoot "fixtures\g2ray_xhttp_regression_test.go"
$XrayXhttpLifecyclePatch = Join-Path $PSScriptRoot "patches\xray-xhttp-lifecycle-5ca.patch"
$XrayResponsivenessPatch = Join-Path $PSScriptRoot "patches\xray-responsiveness-5ca.patch"
$XrayXhttpFramesTests = Join-Path $PSScriptRoot "fixtures\g2ray_xhttp_frames_test.go"
$XrayXhttpWarmTests = Join-Path $PSScriptRoot "fixtures\g2ray_xhttp_warm_test.go"
$XrayXhttpResumeTests = Join-Path $PSScriptRoot "fixtures\g2ray_xhttp_resume_test.go"
$XrayXhttpSilenceTests = Join-Path $PSScriptRoot "fixtures\g2ray_xhttp_silence_test.go"
$XrayXhttpStalledTests = Join-Path $PSScriptRoot "fixtures\g2ray_xhttp_stalled_test.go"
$XrayXhttpRaceTests = Join-Path $PSScriptRoot "fixtures\g2ray_xhttp_race_test.go"
$XrayXhttpOrderTests = Join-Path $PSScriptRoot "fixtures\g2ray_xhttp_order_test.go"
$XrayXhttpLateTests = Join-Path $PSScriptRoot "fixtures\g2ray_xhttp_late_test.go"
$XrayRouteChoiceTests = Join-Path $PSScriptRoot "fixtures\g2ray_route_choice_test.go"
$XrayTunQuicTests = Join-Path $PSScriptRoot "fixtures\g2ray_tun_quic_test.go"
$XrayTunPortTests = Join-Path $PSScriptRoot "fixtures\g2ray_tun_ports_test.go"
$XrayTunCloseTests = Join-Path $PSScriptRoot "fixtures\g2ray_tun_close_test.go"
$XraySocksUdpTests = Join-Path $PSScriptRoot "fixtures\g2ray_socks_udp_test.go"
$XrayFreePortTests = Join-Path $PSScriptRoot "fixtures\g2ray_free_port_test.go"
$XrayFakeDnsTests = Join-Path $PSScriptRoot "fixtures\g2ray_fakedns_restart_test.go"
$XrayXhttpDialTests = Join-Path $PSScriptRoot "fixtures\g2ray_xhttp_dial_regression_test.go"
$XrayXhttpRequestTests = Join-Path $PSScriptRoot "fixtures\g2ray_xhttp_request_lifecycle_test.go"
$XrayVlessXhttpTests = Join-Path $PSScriptRoot "fixtures\g2ray_vless_xhttp_cancel_test.go"
$XrayWebSocketPatch = Join-Path $PSScriptRoot "patches\xray-websocket-integrity-5ca.patch"
$XrayWebSocketTests = Join-Path $PSScriptRoot "fixtures\g2ray_ws_regression_test.go"
$XrayVlessCancelPatch = Join-Path $PSScriptRoot "patches\xray-vless-cancel-5ca.patch"
$XrayRetryTests = Join-Path $PSScriptRoot "fixtures\g2ray_retry_regression_test.go"
$XrayVlessCancelTests = Join-Path $PSScriptRoot "fixtures\g2ray_vless_cancel_test.go"
$LibXrayMeasurePatch = Join-Path $PSScriptRoot "patches\libxray-measure-status.patch"
$LibXrayMeasureTests = Join-Path $PSScriptRoot "fixtures\libxray_measure_status_test.go"
$LibXrayBatchTests = Join-Path $PSScriptRoot "fixtures\libxray_batch_policy_test.go"

function Assert-PinnedMobileTool {
    param(
        [Parameter(Mandatory = $true)]
        [string]$ToolName
    )

    $tool = Get-Command $ToolName -ErrorAction Stop
    $buildInfo = (& go version -m $tool.Source) -join "`n"
    if ($LASTEXITCODE -ne 0) {
        throw "Could not inspect $ToolName build information."
    }
    if ($buildInfo -notmatch "mod\s+golang.org/x/mobile\s+$([regex]::Escape($GomobileVersion))(?:\s|$)") {
        throw "$ToolName does not match the pinned x/mobile revision $GomobileVersion."
    }
}

if (-not $env:ANDROID_HOME) {
    $env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
}
if (-not $env:ANDROID_SDK_ROOT) {
    $env:ANDROID_SDK_ROOT = $env:ANDROID_HOME
}
if (-not $env:JAVA_HOME) {
    $candidate = "C:\Program Files\Android\Android Studio\jbr"
    if (Test-Path $candidate) {
        $env:JAVA_HOME = $candidate
    }
}

$env:ANDROID_NDK_HOME = Join-Path $env:ANDROID_HOME "ndk\$NdkVersion"
$env:GOTOOLCHAIN = $GoVersion
$env:Path = "$env:JAVA_HOME\bin;$env:ANDROID_HOME\cmdline-tools\latest\bin;$env:ANDROID_HOME\platform-tools;$env:USERPROFILE\go\bin;$env:Path"

if (-not (Test-Path $env:ANDROID_NDK_HOME)) {
    throw "Android NDK $NdkVersion is missing at $env:ANDROID_NDK_HOME. Install it with sdkmanager `"ndk;$NdkVersion`" first."
}
if (-not (Test-Path -LiteralPath $AndroidControllerPatch -PathType Leaf)) {
    throw "The required Android controller patch is missing at '$AndroidControllerPatch'."
}
if (-not (Test-Path -LiteralPath $XrayObserverPatch -PathType Leaf)) {
    throw "The required Xray observer patch is missing at '$XrayObserverPatch'."
}
foreach ($inputFile in @($XrayXhttpPatch, $XrayXhttpClosePatch, $XrayXhttpTests,
    $XrayXhttpLifecyclePatch, $XrayXhttpDialTests, $XrayXhttpRequestTests, $XrayVlessXhttpTests)) {
    if (-not (Test-Path -LiteralPath $inputFile -PathType Leaf)) {
        throw "A required XHTTP patch or regression fixture is missing: '$inputFile'."
    }
}
foreach ($inputFile in @($XrayResponsivenessPatch, $XrayXhttpFramesTests, $XrayXhttpWarmTests, $XrayXhttpResumeTests, $XrayXhttpSilenceTests, $XrayXhttpStalledTests, $XrayXhttpRaceTests, $XrayXhttpOrderTests, $XrayXhttpLateTests, $XrayTunQuicTests, $XrayTunPortTests, $XrayTunCloseTests, $XraySocksUdpTests, $XrayFreePortTests, $XrayFakeDnsTests)) {
    if (-not (Test-Path -LiteralPath $inputFile -PathType Leaf)) {
        throw "A required responsiveness patch or regression fixture is missing: '$inputFile'."
    }
}
foreach ($inputFile in @($XrayWebSocketPatch, $XrayWebSocketTests)) {
    if (-not (Test-Path -LiteralPath $inputFile -PathType Leaf)) {
        throw "A required WebSocket patch or regression fixture is missing: '$inputFile'."
    }
}
foreach ($inputFile in @($XrayVlessCancelPatch, $XrayRetryTests, $XrayVlessCancelTests)) {
    if (-not (Test-Path -LiteralPath $inputFile -PathType Leaf)) {
        throw "A required VLESS cancellation patch or regression fixture is missing: '$inputFile'."
    }
}
if (-not (Test-Path -LiteralPath $LibXrayMeasurePatch -PathType Leaf)) {
    throw "The required libXray measurement patch is missing at '$LibXrayMeasurePatch'."
}
if (-not (Test-Path -LiteralPath $LibXrayMeasureTests -PathType Leaf)) {
    throw "The required libXray measurement fixtures are missing at '$LibXrayMeasureTests'."
}
if (-not (Test-Path -LiteralPath $LibXrayBatchTests -PathType Leaf)) {
    throw "The required libXray batch measurement fixtures are missing."
}
if (-not (Get-Command go -ErrorAction SilentlyContinue)) {
    throw "Go $GoVersion is required but the go command was not found."
}
$actualGoVersion = (go env GOVERSION).Trim()
if ($LASTEXITCODE -ne 0 -or $actualGoVersion -ne $GoVersion) {
    throw "libXray must be built with $GoVersion; found '$actualGoVersion'."
}

$WorkDir = [IO.Path]::GetFullPath($WorkDir)
$xrayCoreDir = Join-Path (Split-Path $WorkDir -Parent) "Xray-core"
if ($WorkDir -eq $xrayCoreDir) { throw "The libXray and Xray-core build directories must be different." }
$libXrayOrigin = "https://github.com/XTLS/libXray.git"
$xrayOrigin = "https://github.com/XTLS/Xray-core.git"
# Validate both before touching either checkout, including their sibling path.
Assert-NativeSourceCheckout $WorkDir $libXrayOrigin
Assert-NativeSourceCheckout $xrayCoreDir $xrayOrigin
New-Item -ItemType Directory -Force -Path $OutputDir | Out-Null
New-Item -ItemType Directory -Force -Path (Split-Path $WorkDir -Parent) | Out-Null

if (-not (Test-Path (Join-Path $WorkDir ".git"))) {
    git clone $libXrayOrigin $WorkDir
    if ($LASTEXITCODE -ne 0) { throw "Could not clone the pinned libXray source." }
    Register-NativeSourceCheckout $WorkDir $libXrayOrigin
} else {
    git -C $WorkDir fetch --tags --force origin
    if ($LASTEXITCODE -ne 0) { throw "Could not refresh the pinned libXray source." }
}

Assert-NativeSourceCheckout $WorkDir $libXrayOrigin
git -C $WorkDir -c core.autocrlf=false -c core.eol=lf checkout --force $LibXrayRef
if ($LASTEXITCODE -ne 0) {
    throw "Could not check out pinned libXray ref $LibXrayRef."
}
# Also refresh an unchanged checkout that a previous Windows build wrote as CRLF.
git -C $WorkDir -c core.autocrlf=false -c core.eol=lf checkout-index --force --all
if ($LASTEXITCODE -ne 0) {
    throw "Could not normalize the disposable libXray source checkout."
}
git -C $WorkDir clean -ffdx
if ($LASTEXITCODE -ne 0) {
    throw "Could not clean the disposable libXray build checkout."
}
$resolvedRef = (git -C $WorkDir rev-parse HEAD).Trim()
if ($LibXrayRef -eq "main") {
    Write-Warning "LibXrayRef is 'main'. For production, rerun with -LibXrayRef <tested-commit-sha> and record that SHA."
}
Write-Host "Building libXray ref $LibXrayRef ($resolvedRef)"

if (-not (Test-Path (Join-Path $xrayCoreDir ".git"))) {
    git clone $xrayOrigin $xrayCoreDir
    if ($LASTEXITCODE -ne 0) { throw "Could not clone the pinned Xray-core source." }
    Register-NativeSourceCheckout $xrayCoreDir $xrayOrigin
} else {
    git -C $xrayCoreDir fetch --tags --force origin
    if ($LASTEXITCODE -ne 0) { throw "Could not refresh the pinned Xray-core source." }
}
Assert-NativeSourceCheckout $xrayCoreDir $xrayOrigin
git -C $xrayCoreDir -c core.autocrlf=false -c core.eol=lf checkout --force $XrayCoreRef
if ($LASTEXITCODE -ne 0) {
    throw "Could not check out pinned Xray-core ref $XrayCoreRef."
}
git -C $xrayCoreDir -c core.autocrlf=false -c core.eol=lf checkout-index --force --all
if ($LASTEXITCODE -ne 0) {
    throw "Could not normalize the disposable Xray-core source checkout."
}
git -C $xrayCoreDir clean -ffdx
if ($LASTEXITCODE -ne 0) {
    throw "Could not clean the disposable Xray-core build checkout."
}
$resolvedXrayCoreRef = (git -C $xrayCoreDir rev-parse HEAD).Trim()
git -C $xrayCoreDir apply --check $XrayObserverPatch
if ($LASTEXITCODE -ne 0) {
    throw "The pinned Xray-core source no longer accepts the observer snapshot patch."
}
git -C $xrayCoreDir apply $XrayObserverPatch
if ($LASTEXITCODE -ne 0) {
    throw "Could not apply the Xray observer snapshot patch."
}
$xrayObserverPatchHash = (Get-FileHash $XrayObserverPatch -Algorithm SHA256).Hash
Write-Host "Applied Xray observer snapshot patch $xrayObserverPatchHash at $resolvedXrayCoreRef"

git -C $xrayCoreDir apply --check $XrayXhttpPatch
if ($LASTEXITCODE -ne 0) { throw "The pinned Xray source does not accept the XHTTP concurrency patch." }
git -C $xrayCoreDir apply $XrayXhttpPatch
if ($LASTEXITCODE -ne 0) { throw "Could not apply the XHTTP concurrency patch." }
git -C $xrayCoreDir apply --check $XrayXhttpClosePatch
if ($LASTEXITCODE -ne 0) { throw "The pinned Xray source does not accept the XHTTP close-error patch." }
git -C $xrayCoreDir apply $XrayXhttpClosePatch
if ($LASTEXITCODE -ne 0) { throw "Could not apply the XHTTP close-error patch." }
$xrayXhttpPatchHash = (Get-FileHash $XrayXhttpPatch -Algorithm SHA256).Hash
$xrayXhttpClosePatchHash = (Get-FileHash $XrayXhttpClosePatch -Algorithm SHA256).Hash
git -C $xrayCoreDir apply --check $XrayWebSocketPatch
if ($LASTEXITCODE -ne 0) { throw "The pinned Xray source does not accept the WebSocket integrity patch." }
git -C $xrayCoreDir apply $XrayWebSocketPatch
if ($LASTEXITCODE -ne 0) { throw "Could not apply the WebSocket integrity patch." }
$xrayWebSocketPatchHash = (Get-FileHash $XrayWebSocketPatch -Algorithm SHA256).Hash
git -C $xrayCoreDir apply --check $XrayVlessCancelPatch
if ($LASTEXITCODE -ne 0) { throw "The pinned Xray source does not accept the VLESS cancellation patch." }
git -C $xrayCoreDir apply $XrayVlessCancelPatch
if ($LASTEXITCODE -ne 0) { throw "Could not apply the VLESS cancellation patch." }
$xrayVlessCancelPatchHash = (Get-FileHash $XrayVlessCancelPatch -Algorithm SHA256).Hash
git -C $xrayCoreDir apply --check $XrayXhttpLifecyclePatch
if ($LASTEXITCODE -ne 0) { throw "The pinned Xray source does not accept the XHTTP lifecycle patch." }
git -C $xrayCoreDir apply $XrayXhttpLifecyclePatch
if ($LASTEXITCODE -ne 0) { throw "Could not apply the XHTTP lifecycle patch." }
git -C $xrayCoreDir apply --check $XrayResponsivenessPatch
if ($LASTEXITCODE -ne 0) { throw "The pinned Xray source does not accept the responsiveness patch." }
git -C $xrayCoreDir apply $XrayResponsivenessPatch
if ($LASTEXITCODE -ne 0) { throw "Could not apply the responsiveness patch." }
$xrayResponsivenessPatchHash = (Get-FileHash $XrayResponsivenessPatch -Algorithm SHA256).Hash
$xrayXhttpLifecyclePatchHash = (Get-FileHash $XrayXhttpLifecyclePatch -Algorithm SHA256).Hash
Copy-Item -LiteralPath $XrayXhttpTests -Destination (Join-Path $xrayCoreDir "transport\internet\splithttp\g2ray_xhttp_regression_test.go")
Copy-Item -LiteralPath $XrayXhttpDialTests -Destination (Join-Path $xrayCoreDir "transport\internet\splithttp\g2ray_xhttp_dial_regression_test.go")
Copy-Item -LiteralPath $XrayXhttpRequestTests -Destination (Join-Path $xrayCoreDir "transport\internet\splithttp\g2ray_xhttp_request_lifecycle_test.go")
Copy-Item -LiteralPath $XrayXhttpFramesTests -Destination (Join-Path $xrayCoreDir "transport\internet\splithttp\g2ray_xhttp_frames_test.go")
Copy-Item -LiteralPath $XrayXhttpWarmTests -Destination (Join-Path $xrayCoreDir "transport\internet\splithttp\g2ray_xhttp_warm_test.go")
Copy-Item -LiteralPath $XrayXhttpResumeTests -Destination (Join-Path $xrayCoreDir "transport\internet\splithttp\g2ray_xhttp_resume_test.go")
Copy-Item -LiteralPath $XrayXhttpSilenceTests -Destination (Join-Path $xrayCoreDir "transport\internet\splithttp\g2ray_xhttp_silence_test.go")
Copy-Item -LiteralPath $XrayXhttpStalledTests -Destination (Join-Path $xrayCoreDir "transport\internet\splithttp\g2ray_xhttp_stalled_test.go")
Copy-Item -LiteralPath $XrayXhttpRaceTests -Destination (Join-Path $xrayCoreDir "transport\internet\splithttp\g2ray_xhttp_race_test.go")
Copy-Item -LiteralPath $XrayXhttpOrderTests -Destination (Join-Path $xrayCoreDir "transport\internet\splithttp\g2ray_xhttp_order_test.go")
Copy-Item -LiteralPath $XrayXhttpLateTests -Destination (Join-Path $xrayCoreDir "transport\internet\splithttp\g2ray_xhttp_late_test.go")
Copy-Item -LiteralPath $XrayRouteChoiceTests -Destination (Join-Path $xrayCoreDir "app\router\g2ray_route_choice_test.go")
Copy-Item -LiteralPath $XrayTunQuicTests -Destination (Join-Path $xrayCoreDir "proxy\tun\g2ray_tun_quic_test.go")
Copy-Item -LiteralPath $XrayTunPortTests -Destination (Join-Path $xrayCoreDir "proxy\tun\g2ray_tun_ports_test.go")
Copy-Item -LiteralPath $XrayTunCloseTests -Destination (Join-Path $xrayCoreDir "proxy\tun\g2ray_tun_close_test.go")
Copy-Item -LiteralPath $XraySocksUdpTests -Destination (Join-Path $xrayCoreDir "proxy\socks\g2ray_socks_udp_test.go")
Copy-Item -LiteralPath $XrayFreePortTests -Destination (Join-Path $xrayCoreDir "transport\internet\g2ray_free_port_test.go")
Copy-Item -LiteralPath $XrayFakeDnsTests -Destination (Join-Path $xrayCoreDir "app\dns\fakedns\g2ray_fakedns_restart_test.go")
Copy-Item -LiteralPath $XrayVlessXhttpTests -Destination (Join-Path $xrayCoreDir "proxy\vless\outbound\g2ray_vless_xhttp_cancel_test.go")
Copy-Item -LiteralPath $XrayWebSocketTests -Destination (Join-Path $xrayCoreDir "transport\internet\websocket\g2ray_ws_regression_test.go")
Copy-Item -LiteralPath $XrayRetryTests -Destination (Join-Path $xrayCoreDir "common\retry\g2ray_retry_regression_test.go")
Copy-Item -LiteralPath $XrayVlessCancelTests -Destination (Join-Path $xrayCoreDir "proxy\vless\outbound\g2ray_vless_cancel_test.go")
Push-Location $xrayCoreDir
try {
    go test ./transport/internet/splithttp -run '^TestG2RayX' -count=1 -timeout=180s
    if ($LASTEXITCODE -ne 0) { throw "The patched XHTTP byte-integrity, concurrency or close-error fixtures failed." }
    go test ./app/router -run '^TestG2RayRouteChoice' -count=1 -timeout=60s
    if ($LASTEXITCODE -ne 0) { throw "The patched route choice fixture failed." }
    go test ./proxy/tun -count=1 -timeout=60s
    if ($LASTEXITCODE -ne 0) { throw "The patched TUN QUIC rejection, port reuse or close fixtures failed." }
    # Only Linux can show the shared ports of the second one; CI runs it there.
    go test ./proxy/socks ./transport/internet -run '^TestG2Ray' -count=1 -timeout=60s
    if ($LASTEXITCODE -ne 0) { throw "The patched local UDP relay fixtures failed." }
    go test ./app/dns/fakedns -count=1 -timeout=60s
    if ($LASTEXITCODE -ne 0) { throw "The patched FakeDNS restart fixtures failed." }
    go test ./transport/internet/websocket -run '^TestG2RayWS' -count=1 -timeout=90s
    if ($LASTEXITCODE -ne 0) { throw "The patched WebSocket integrity or deadline fixtures failed." }
    go test ./common/retry ./proxy/vless/outbound -count=1 -timeout=90s
    if ($LASTEXITCODE -ne 0) { throw "The patched VLESS cancellation or legacy retry fixtures failed." }
} finally { Pop-Location }

git -C $WorkDir apply --check $LibXrayMeasurePatch
if ($LASTEXITCODE -ne 0) {
    throw "The pinned libXray source no longer accepts the measurement-status patch."
}
git -C $WorkDir apply $LibXrayMeasurePatch
if ($LASTEXITCODE -ne 0) {
    throw "Could not apply the libXray measurement-status patch."
}
$libXrayMeasurePatchHash = (Get-FileHash $LibXrayMeasurePatch -Algorithm SHA256).Hash
Write-Host "Applied libXray measurement-status patch $libXrayMeasurePatchHash at $resolvedRef"
Copy-Item -LiteralPath $LibXrayMeasureTests -Destination (Join-Path $WorkDir "nodep\g2ray_measure_status_test.go")
Copy-Item -LiteralPath $LibXrayBatchTests -Destination (Join-Path $WorkDir "xray\g2ray_batch_policy_test.go")
git -C $WorkDir apply --check $AndroidControllerPatch
if ($LASTEXITCODE -ne 0) {
    throw "The pinned libXray source no longer accepts the Android controller patch."
}
git -C $WorkDir apply $AndroidControllerPatch
if ($LASTEXITCODE -ne 0) {
    throw "Could not apply the Android controller patch."
}
Copy-Item -LiteralPath (Join-Path $PSScriptRoot "fixtures\libxray_route_test.go") -Destination (Join-Path $WorkDir "xray\g2ray_route_test.go")
Push-Location $WorkDir
try {
    go mod edit '-replace=github.com/xtls/xray-core=../Xray-core'
    if ($LASTEXITCODE -ne 0) { throw "Could not select the patched local Xray-core for native fixtures." }
    $testCoreDir = (go list -m -f '{{if .Replace}}{{.Replace.Dir}}{{end}}' github.com/xtls/xray-core).Trim()
    if ($LASTEXITCODE -ne 0 -or -not $testCoreDir -or [IO.Path]::GetFullPath($testCoreDir) -ne $xrayCoreDir) {
        throw "Native fixtures must use this build's patched Xray-core, not a module-cache copy."
    }
    go test ./nodep ./xray -run TestG2Ray -count=1
    if ($LASTEXITCODE -ne 0) {
        throw "The patched native measurement or route-switch fixtures failed."
    }
} finally {
    Pop-Location
}

$androidWrapper = Join-Path $WorkDir "android_wrapper.go"
if (-not (Test-Path -LiteralPath $androidWrapper -PathType Leaf)) {
    throw "The pinned libXray source is missing android_wrapper.go after patching."
}
$androidWrapperContent = Get-Content -LiteralPath $androidWrapper -Raw
if ($androidWrapperContent -notmatch 'RegisterDialerController\(func\(fd uintptr\) bool' -or
    $androidWrapperContent -notmatch 'RegisterListenerController\(func\(fd uintptr\) bool' -or
    $androidWrapperContent -notmatch 'return controller\.ProtectFd\(int\(fd\)\)') {
    throw "The Android controller patch did not update the Go wrapper callback signatures."
}
$androidControllerPatchHash = (Get-FileHash $AndroidControllerPatch -Algorithm SHA256).Hash
Write-Host "Applied idempotent Android socket-controller patch $androidControllerPatchHash"

$buildPy = Join-Path $WorkDir "build\app\build.py"
$content = Get-Content $buildPy -Raw
$preparePattern = '(?s)    def prepare_gomobile\(self\):.*?    def prepare_static_lib\(self\):'
$prepareMatches = [regex]::Matches($content, $preparePattern)
if ($prepareMatches.Count -ne 1) {
    throw "Expected exactly one libXray prepare_gomobile function, found $($prepareMatches.Count)."
}
$replacement = @'
    def prepare_gomobile(self):
        # The production wrapper installs and attests gomobile and gobind.
        # Do not let upstream replace either pinned tool with @latest.
        return

'@
$content = [regex]::Replace(
    $content,
    $preparePattern,
    $replacement + "    def prepare_static_lib(self):"
)
[System.IO.File]::WriteAllText($buildPy, $content, [System.Text.UTF8Encoding]::new($false))
if ((Get-Content $buildPy -Raw) -match 'golang\.org/x/mobile/cmd/(?:gomobile|gobind)@latest') {
    throw "The patched libXray Android build still contains a mutable x/mobile @latest dependency."
}
Write-Host "Patched libXray build.py to preserve the pinned mobile toolchain."

$androidBuildPy = Join-Path $WorkDir "build\app\android.py"
$androidBuildContent = Get-Content $androidBuildPy -Raw
$androidLdflagsPattern = '(?m)^\s*"-ldflags=-checklinkname=0 -extldflags=-Wl,-z,max-page-size=16384",\s*$'
$androidLdflagsMatches = [regex]::Matches($androidBuildContent, $androidLdflagsPattern)
if ($androidLdflagsMatches.Count -ne 1) {
    throw "Expected exactly one libXray Android linker-flag entry, found $($androidLdflagsMatches.Count)."
}
$deterministicAndroidFlags = @'
                "-trimpath",
                "-ldflags=-buildid= -checklinkname=0 -extldflags=-Wl,--build-id=none,-z,max-page-size=16384",
'@
$androidBuildContent = [regex]::Replace(
    $androidBuildContent,
    $androidLdflagsPattern,
    $deterministicAndroidFlags
)
[System.IO.File]::WriteAllText(
    $androidBuildPy,
    $androidBuildContent,
    [System.Text.UTF8Encoding]::new($false)
)
Write-Host "Patched libXray Android flags for path-independent, build-ID-free native outputs."

go install "golang.org/x/mobile/cmd/gomobile@$GomobileVersion"
if ($LASTEXITCODE -ne 0) {
    throw "Could not install pinned gomobile $GomobileVersion."
}
go install "golang.org/x/mobile/cmd/gobind@$GomobileVersion"
if ($LASTEXITCODE -ne 0) {
    throw "Could not install pinned gobind $GomobileVersion."
}

Assert-PinnedMobileTool -ToolName "gomobile"
Assert-PinnedMobileTool -ToolName "gobind"

Push-Location $WorkDir
try {
    go get -tool "golang.org/x/mobile/cmd/gobind@$GomobileVersion"
    if ($LASTEXITCODE -ne 0) {
        throw "Could not pin the x/mobile tool dependency in libXray's module."
    }
    go mod tidy
    if ($LASTEXITCODE -ne 0) {
        throw "Could not tidy libXray's pinned module graph."
    }
    $resolvedMobileVersion = (go list -m -f '{{.Version}}' golang.org/x/mobile).Trim()
    if ($LASTEXITCODE -ne 0 -or $resolvedMobileVersion -ne $GomobileVersion) {
        throw "libXray resolved x/mobile '$resolvedMobileVersion' instead of '$GomobileVersion'."
    }
} finally {
    Pop-Location
}

python (Join-Path $WorkDir "build\main.py") android local
if ($LASTEXITCODE -ne 0) {
    throw "libXray Android build failed with exit code $LASTEXITCODE."
}

$postBuildGoVersion = (go env GOVERSION).Trim()
if ($LASTEXITCODE -ne 0 -or $postBuildGoVersion -ne $GoVersion) {
    throw "The Go toolchain changed during the build; expected $GoVersion, found '$postBuildGoVersion'."
}
Assert-PinnedMobileTool -ToolName "gomobile"
Assert-PinnedMobileTool -ToolName "gobind"

$builtAar = Join-Path $WorkDir "libXray.aar"
if (-not (Test-Path $builtAar)) {
    throw "libXray build finished without producing $builtAar"
}

Copy-Item $builtAar (Join-Path $OutputDir "libXray.aar") -Force
$aarHash = (Get-FileHash (Join-Path $OutputDir "libXray.aar") -Algorithm SHA256).Hash
@"
libxray.ref=$resolvedRef
libxray.sha256=$aarHash
libxray.go=$postBuildGoVersion
libxray.gomobile=$GomobileVersion
libxray.gobind=$GomobileVersion
libxray.android.controller.patch.sha256=$androidControllerPatchHash
libxray.xray.ref=$resolvedXrayCoreRef
libxray.xray.observer.patch.sha256=$xrayObserverPatchHash
libxray.xray.xhttp.patch.sha256=$xrayXhttpPatchHash
libxray.xray.xhttp.close.patch.sha256=$xrayXhttpClosePatchHash
libxray.xray.websocket.patch.sha256=$xrayWebSocketPatchHash
libxray.xray.vless.cancel.patch.sha256=$xrayVlessCancelPatchHash
libxray.xray.xhttp.lifecycle.patch.sha256=$xrayXhttpLifecyclePatchHash
libxray.xray.responsiveness.patch.sha256=$xrayResponsivenessPatchHash
libxray.measure.patch.sha256=$libXrayMeasurePatchHash
"@ | Set-Content (Join-Path $OutputDir "libXray.properties") -Encoding ascii
Write-Host "Copied libXray.aar to $OutputDir"
Write-Host "libXray commit: $resolvedRef"
Write-Host "libXray SHA-256: $aarHash"
