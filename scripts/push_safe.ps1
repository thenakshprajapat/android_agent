param(
    [string]$Message = "update",
    [switch]$DryRun
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

$RepoRoot = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
Push-Location $RepoRoot

try {
    $PatternsFile = Join-Path $RepoRoot "config\patterns.txt"
    if (-not (Test-Path $PatternsFile -PathType Leaf)) {
        Write-Output "missing config/patterns.txt. Create it locally, see README."
        exit 4
    }
    $PersonalTermsFile = Join-Path $RepoRoot "config\personal_terms.txt"
    if (-not (Test-Path $PersonalTermsFile -PathType Leaf)) {
        Write-Output "missing config/personal_terms.txt. Create it locally, see README."
        exit 4
    }

    $Rules = New-Object System.Collections.Generic.List[object]
    function Add-Rule([string]$Name, [string]$Pattern, [string]$Placeholder) {
        $opts = [System.Text.RegularExpressions.RegexOptions]::Compiled -bor
            [System.Text.RegularExpressions.RegexOptions]::IgnoreCase
        $Rules.Add([PSCustomObject]@{
            Name        = $Name
            Regex       = New-Object System.Text.RegularExpressions.Regex($Pattern, $opts)
            Placeholder = $Placeholder
        })
    }

    foreach ($rawLine in (Get-Content $PatternsFile)) {
        $trimmed = $rawLine.Trim()
        if ($trimmed -eq "" -or $trimmed.StartsWith("#")) { continue }
        $bar = $trimmed.IndexOf("|")
        if ($bar -le 0 -or $bar -ge ($trimmed.Length - 1)) {
            Write-Output "invalid line in config/patterns.txt (expected TAG|regex)"
            exit 4
        }
        $tag = $trimmed.Substring(0, $bar).Trim().ToUpperInvariant()
        $pat = $trimmed.Substring($bar + 1)
        $ph = switch ($tag) {
            "KEY"      { "<REDACTED_API_KEY>" }
            "PRIVKEY"  { "<REDACTED_PRIVATE_KEY>" }
            "TOKEN"    { "<REDACTED_TOKEN>" }
            "PASSWORD" { "<REDACTED_PASSWORD>" }
            "PHONE"    { "<REDACTED_PHONE>" }
            "EMAIL"    { "<REDACTED_EMAIL>" }
            "PATH"     { "<REDACTED_PATH>" }
            default    { "<REDACTED>" }
        }
        Add-Rule $tag $pat $ph
    }

    if ($Rules.Count -eq 0) {
        Write-Output "config/patterns.txt contains no active patterns. Refusing to continue."
        exit 4
    }

    $terms = Get-Content $PersonalTermsFile | ForEach-Object { $_.Trim() } |
        Where-Object { $_ -ne "" -and -not $_.StartsWith("#") }
    foreach ($term in $terms) {
        $esc = [System.Text.RegularExpressions.Regex]::Escape($term)
        Add-Rule "NAME" "\b$esc\b" "<REDACTED_NAME>"
    }

    $BinaryExts = @(
        ".jar", ".png", ".jpg", ".jpeg", ".webp", ".gif", ".ico",
        ".apk", ".aab", ".dex", ".so", ".zip", ".keystore", ".jks",
        ".class", ".bin", ".pdf", ".ttf", ".otf"
    )

    function Test-BinaryFile([string]$FullPath) {
        $ext = [System.IO.Path]::GetExtension($FullPath).ToLowerInvariant()
        if ($BinaryExts -contains $ext) { return $true }
        $fs = [System.IO.File]::OpenRead($FullPath)
        try {
            $buf = New-Object byte[] 8192
            $read = $fs.Read($buf, 0, $buf.Length)
            for ($i = 0; $i -lt $read; $i++) {
                if ($buf[$i] -eq 0) { return $true }
            }
            return $false
        } finally {
            $fs.Dispose()
        }
    }

    # a) SCOPE (no self-exclusion; every skipped file logs a WARNING)
    $rawFiles = @(git ls-files --cached --others --exclude-standard)
    $ScopedFiles = New-Object System.Collections.Generic.List[string]
    foreach ($f in $rawFiles) {
        if (-not $f) { continue }
        $rel = ($f -replace '\\', '/').Trim()
        if ($rel -match '(^|/)build/') {
            Write-Output "WARNING: skipping $rel (under build/)"
            continue
        }
        if ($rel -match '(^|/)\.gradle/') {
            Write-Output "WARNING: skipping $rel (under .gradle/)"
            continue
        }
        $full = Join-Path $RepoRoot ($rel -replace '/', '\')
        if (-not (Test-Path $full -PathType Leaf)) {
            Write-Output "WARNING: skipping $rel (missing or non-regular file)"
            continue
        }
        if (Test-BinaryFile $full) {
            Write-Output "WARNING: skipping $rel (binary file)"
            continue
        }
        $ScopedFiles.Add($rel)
    }

    # c) HISTORY CHECK
    $allRevs = @(git rev-list --all 2>$null)
    if ($allRevs.Count -gt 0) {
        $curCommit = ""
        $curFile = ""
        $historyHits = 0
        foreach ($line in (git log -p --all)) {
            if ($line -match '^commit ([0-9a-f]{40})') {
                $curCommit = $Matches[1]
                continue
            }
            if ($line -match '^\+\+\+ b/(.+)$') {
                $curFile = ($Matches[1] -replace '\\', '/').Trim()
                continue
            }
            if ($line.StartsWith("+++") -or $line.StartsWith("---") -or $line.StartsWith("@@")) { continue }
            if ($line.StartsWith("+") -or $line.StartsWith(" ")) {
                $content = $line.Substring(1)
                foreach ($rule in $Rules) {
                    if ($rule.Regex.IsMatch($content)) {
                        Write-Output "history match: commit=$curCommit file=$curFile type=$($rule.Name)"
                        $historyHits++
                    }
                }
            }
        }
        if ($historyHits -gt 0) {
            Write-Error "History scan failed with $historyHits match(es). Exiting with code 2." -ErrorAction Continue
            exit 2
        }
        Write-Output "History check: clean ($($allRevs.Count) commit(s) scanned)."
    } else {
        Write-Output "History check: clean (0 commits in repository)."
    }

    # d) REDACT (or preview in -DryRun)
    $redactionCount = 0
    $utf8NoBom = New-Object System.Text.UTF8Encoding($false)

    foreach ($rel in $ScopedFiles) {
        $full = Join-Path $RepoRoot ($rel -replace '/', '\')
        $rawText = [System.IO.File]::ReadAllText($full, $utf8NoBom)
        $hasCrLf = $rawText.Contains("`r`n")
        $lines = $rawText -split "`r?`n", -1
        $fileChanged = $false

        for ($idx = 0; $idx -lt $lines.Length; $idx++) {
            $line = $lines[$idx]
            $lineNo = $idx + 1
            foreach ($rule in $Rules) {
                $matches = $rule.Regex.Matches($line)
                if ($matches.Count -gt 0) {
                    foreach ($m in $matches) {
                        $redactionCount++
                        if ($DryRun) {
                            Write-Output "would redact ${rel}:${lineNo} $($rule.Name)"
                        } else {
                            Write-Output "redacted ${rel}:${lineNo} $($rule.Name)"
                        }
                    }
                    if (-not $DryRun) {
                        $line = $rule.Regex.Replace($line, $rule.Placeholder)
                        $lines[$idx] = $line
                        $fileChanged = $true
                    }
                }
            }
        }

        if ($fileChanged -and (-not $DryRun)) {
            $sep = if ($hasCrLf) { "`r`n" } else { "`n" }
            [System.IO.File]::WriteAllText($full, ($lines -join $sep), $utf8NoBom)
        }
    }

    if ($DryRun) {
        Write-Output "Dry run complete: files_scanned=$($ScopedFiles.Count) script_scanned=$($ScopedFiles -contains 'scripts/push_safe.ps1') would_redact=$redactionCount"
        exit 0
    }

    # e) RE-SCAN working tree
    $rescanHits = 0
    foreach ($rel in $ScopedFiles) {
        $full = Join-Path $RepoRoot ($rel -replace '/', '\')
        $lines = ([System.IO.File]::ReadAllText($full, $utf8NoBom)) -split "`r?`n", -1
        for ($idx = 0; $idx -lt $lines.Length; $idx++) {
            foreach ($rule in $Rules) {
                if ($rule.Regex.IsMatch($lines[$idx])) {
                    Write-Output "re-scan match: ${rel}:$($idx + 1) $($rule.Name)"
                    $rescanHits++
                }
            }
        }
    }
    if ($rescanHits -gt 0) {
        Write-Error "Working-tree re-scan found $rescanHits remaining match(es). Exiting with code 3." -ErrorAction Continue
        exit 3
    }

    # f) STAGE, SCAN STAGED DIFF, COMMIT, AND PUSH
    git add -A

    $stagedFile = ""
    $stagedHits = 0
    foreach ($dLine in (git diff --cached)) {
        if ($dLine -match '^\+\+\+ b/(.+)$') {
            $stagedFile = ($Matches[1] -replace '\\', '/').Trim()
            continue
        }
        if ($dLine.StartsWith("+") -and -not $dLine.StartsWith("+++")) {
            $added = $dLine.Substring(1)
            foreach ($rule in $Rules) {
                if ($rule.Regex.IsMatch($added)) {
                    Write-Output "staged diff match: ${stagedFile} $($rule.Name)"
                    $stagedHits++
                }
            }
        }
    }
    if ($stagedHits -gt 0) {
        Write-Error "Staged diff scan failed with $stagedHits match(es). Exiting with code 3." -ErrorAction Continue
        exit 3
    }

    Write-Output "--- git diff --cached --stat ---"
    git diff --cached --stat

    git diff --cached --quiet
    if ($LASTEXITCODE -eq 0) {
        Write-Output "No staged changes to commit."
        exit 0
    }

    git commit -m $Message
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
    $commitHash = (git rev-parse --short HEAD).Trim()

    git push origin HEAD
    $pushExit = $LASTEXITCODE
    $pushStatus = if ($pushExit -eq 0) { "success" } else { "failed (exit $pushExit)" }

    # g) REPORT
    Write-Output "Report: files_scanned=$($ScopedFiles.Count) redactions=$redactionCount commit=$commitHash push=$pushStatus"
    if ($pushExit -ne 0) { exit $pushExit }
} finally {
    Pop-Location
}
