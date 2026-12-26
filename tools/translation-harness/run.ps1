$ErrorActionPreference = "Stop"

$harnessDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$repoRoot = Resolve-Path (Join-Path $harnessDir "..\..")
$gradlew = Join-Path $repoRoot "gradlew.bat"

if (-not (Test-Path -LiteralPath $gradlew)) {
    throw "Cannot find gradlew.bat at $gradlew"
}

# Resolve JDK 21 automatically (including portable JDK extracts not registered in Windows Registry)
$defaultJdk21 = "C:\CodexTools\jdk21\jdk-21.0.13+9"
$needsJdk21 = [string]::IsNullOrWhiteSpace($env:JAVA_HOME) -or -not (Test-Path -LiteralPath "$env:JAVA_HOME\bin\java.exe")
if (-not $needsJdk21 -and (Test-Path -LiteralPath "$defaultJdk21\bin\java.exe") -and ($env:JAVA_HOME -notmatch "21")) {
    $needsJdk21 = $true
}
if ($needsJdk21 -and (Test-Path -LiteralPath "$defaultJdk21\bin\java.exe")) {
    $env:JAVA_HOME = $defaultJdk21
}
if (-not [string]::IsNullOrWhiteSpace($env:JAVA_HOME)) {
    $env:PATH = "$env:JAVA_HOME\bin;$env:PATH"
}

# Resolve DEEPSEEK_API_KEY across Process / User / Machine scopes while trimming accidental
# leading/trailing spaces on environment variable names. Never echo or log the secret value.
if ([string]::IsNullOrWhiteSpace($env:DEEPSEEK_API_KEY)) {
    :scopeSearch foreach ($scope in @("Process", "User", "Machine")) {
        $vars = [Environment]::GetEnvironmentVariables($scope)
        foreach ($rawKey in $vars.Keys) {
            if ($null -ne $rawKey -and $rawKey.ToString().Trim().Equals("DEEPSEEK_API_KEY", [System.StringComparison]::OrdinalIgnoreCase)) {
                $val = $vars[$rawKey]
                if ($null -ne $val -and -not [string]::IsNullOrWhiteSpace($val.ToString())) {
                    $env:DEEPSEEK_API_KEY = $val.ToString().Trim()
                    break scopeSearch
                }
            }
        }
    }
}

function Format-GradleCommandLineArg([string]$arg) {
    if ($null -eq $arg) { return '""' }
    if ($arg -notmatch '[\s"\\]') { return $arg }
    $escaped = $arg -replace '(\\*)"', '$1$1\"'
    $escaped = $escaped -replace '(\\+)$', '$1$1'
    return '"' + $escaped + '"'
}

if ($args.Count -eq 0) {
    & $gradlew -p $harnessDir --console=plain run
    exit $LASTEXITCODE
}

$joinedArgs = ($args | ForEach-Object { Format-GradleCommandLineArg ([string]$_) }) -join " "
& $gradlew -p $harnessDir --console=plain run "--args=$joinedArgs"
exit $LASTEXITCODE
