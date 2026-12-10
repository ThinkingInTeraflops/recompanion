# NSP Extractor - Windows interface for nsp-extract.js
# Start it by double-clicking "NSP Extractor.bat".
param(
    [string]$Nsp,
    [string]$Keys,
    [string]$Out,
    [switch]$AutoStart,   # begin extracting immediately
    [switch]$AutoClose    # close when finished (exit code 0 = success)
)

Add-Type -AssemblyName System.Windows.Forms
Add-Type -AssemblyName System.Drawing
[System.Windows.Forms.Application]::EnableVisualStyles()

$here = Split-Path -Parent $MyInvocation.MyCommand.Path
$extractor = Join-Path $here 'nsp-extract.js'
$settingsFile = Join-Path $here 'gui-settings.json'
$script:proc = $null
$script:task = $null
$script:exitCode = 1
$script:lastError = ''
$script:cancelled = $false

$nodeCmd = Get-Command node -ErrorAction SilentlyContinue
if (-not $nodeCmd) {
    [System.Windows.Forms.MessageBox]::Show('Node.js was not found. Install it from nodejs.org, then start this again.', 'NSP Extractor', 'OK', 'Error') | Out-Null
    exit 1
}

# Remember the keys file between runs.
if (-not $Keys -and (Test-Path $settingsFile)) {
    try { $Keys = (Get-Content $settingsFile -Raw | ConvertFrom-Json).keys } catch {}
}
if (-not $Keys) {
    foreach ($c in @((Join-Path $here 'prod.keys'), (Join-Path $env:USERPROFILE '.switch\prod.keys'))) {
        if (Test-Path $c) { $Keys = $c; break }
    }
}

# ------------------------------------------------------------------ layout

$form = New-Object System.Windows.Forms.Form
$form.Text = 'NSP Extractor'
$form.ClientSize = New-Object System.Drawing.Size(660, 520)
$form.MinimumSize = New-Object System.Drawing.Size(560, 420)
$form.StartPosition = 'CenterScreen'
$form.Font = New-Object System.Drawing.Font('Segoe UI', 9)
$form.AllowDrop = $true

function New-Row([string]$label, [int]$y) {
    $l = New-Object System.Windows.Forms.Label
    $l.Text = $label
    $l.Location = New-Object System.Drawing.Point(12, ($y + 4))
    $l.Size = New-Object System.Drawing.Size(100, 20)
    $t = New-Object System.Windows.Forms.TextBox
    $t.Location = New-Object System.Drawing.Point(115, $y)
    $t.Size = New-Object System.Drawing.Size(445, 23)
    $t.Anchor = 'Top,Left,Right'
    $b = New-Object System.Windows.Forms.Button
    $b.Text = 'Browse...'
    $b.Location = New-Object System.Drawing.Point(568, ($y - 1))
    $b.Size = New-Object System.Drawing.Size(80, 25)
    $b.Anchor = 'Top,Right'
    $form.Controls.AddRange(@($l, $t, $b))
    return @{ Text = $t; Button = $b }
}

$nspRow = New-Row 'NSP file' 14
$keysRow = New-Row 'Keys (prod.keys)' 48
$outRow = New-Row 'Output folder' 82
$nspRow.Text.Text = $Nsp
$keysRow.Text.Text = $Keys
$outRow.Text.Text = $Out

function New-Check([string]$text, [int]$x, [bool]$checked) {
    $c = New-Object System.Windows.Forms.CheckBox
    $c.Text = $text
    $c.Checked = $checked
    $c.Location = New-Object System.Drawing.Point($x, 116)
    $c.Size = New-Object System.Drawing.Size(80, 22)
    $form.Controls.Add($c)
    return $c
}
$chkExefs = New-Check 'ExeFS' 115 $true
$chkRomfs = New-Check 'RomFS' 200 $true
$chkLogo = New-Check 'Logo' 285 $false

function New-Button([string]$text, [int]$x, [int]$w) {
    $b = New-Object System.Windows.Forms.Button
    $b.Text = $text
    $b.Location = New-Object System.Drawing.Point($x, 148)
    $b.Size = New-Object System.Drawing.Size($w, 30)
    $form.Controls.Add($b)
    return $b
}
$btnExtract = New-Button 'Extract' 115 110
$btnCancel = New-Button 'Cancel' 233 90
$btnOpen = New-Button 'Open output folder' 331 150
$btnCancel.Enabled = $false
$btnOpen.Enabled = $false
$form.AcceptButton = $btnExtract

$bar = New-Object System.Windows.Forms.ProgressBar
$bar.Location = New-Object System.Drawing.Point(12, 192)
$bar.Size = New-Object System.Drawing.Size(636, 22)
$bar.Anchor = 'Top,Left,Right'
$bar.Maximum = 1000

$status = New-Object System.Windows.Forms.Label
$status.Location = New-Object System.Drawing.Point(12, 219)
$status.Size = New-Object System.Drawing.Size(636, 20)
$status.Anchor = 'Top,Left,Right'
$status.Text = 'Choose an NSP file and your prod.keys, then press Extract.'

$log = New-Object System.Windows.Forms.TextBox
$log.Multiline = $true
$log.ReadOnly = $true
$log.ScrollBars = 'Vertical'
$log.Location = New-Object System.Drawing.Point(12, 244)
$log.Size = New-Object System.Drawing.Size(636, 264)
$log.Anchor = 'Top,Bottom,Left,Right'
$log.Font = New-Object System.Drawing.Font('Consolas', 9)
$log.BackColor = [System.Drawing.SystemColors]::Window
$form.Controls.AddRange(@($bar, $status, $log))

$timer = New-Object System.Windows.Forms.Timer
$timer.Interval = 80

# ------------------------------------------------------------------ behaviour

function Get-DefaultOut([string]$nspPath) {
    $name = [System.IO.Path]::GetFileNameWithoutExtension($nspPath) + '_extracted'
    return Join-Path ([System.IO.Path]::GetDirectoryName($nspPath)) $name
}

function Set-Nsp([string]$nspPath) {
    $nspRow.Text.Text = $nspPath
    $outRow.Text.Text = Get-DefaultOut $nspPath
}

function Format-Size([double]$bytes) {
    if ($bytes -ge 1GB) { return ('{0:N2} GB' -f ($bytes / 1GB)) }
    return ('{0:N0} MB' -f ($bytes / 1MB))
}

function Set-Busy([bool]$busy) {
    $btnExtract.Enabled = -not $busy
    $btnCancel.Enabled = $busy
    foreach ($r in @($nspRow, $keysRow, $outRow)) { $r.Text.Enabled = -not $busy; $r.Button.Enabled = -not $busy }
    foreach ($c in @($chkExefs, $chkRomfs, $chkLogo)) { $c.Enabled = -not $busy }
}

function Show-Problem([string]$message) {
    [System.Windows.Forms.MessageBox]::Show($form, $message, 'NSP Extractor', 'OK', 'Warning') | Out-Null
}

# Quote one argument for the Windows command line.
function Format-Arg([string]$a) {
    return '"' + ($a -replace '(\\+)$', '$1$1') + '"'
}

function Start-Extract {
    $nspPath = $nspRow.Text.Text.Trim().Trim('"')
    $keysPath = $keysRow.Text.Text.Trim().Trim('"')
    $outPath = $outRow.Text.Text.Trim().Trim('"')
    if (-not $nspPath -or -not (Test-Path -LiteralPath $nspPath -PathType Leaf)) { Show-Problem 'Choose an NSP file first.'; return }
    if (-not $keysPath -or -not (Test-Path -LiteralPath $keysPath -PathType Leaf)) { Show-Problem 'Choose your prod.keys file first.'; return }
    if (-not $chkExefs.Checked -and -not $chkRomfs.Checked -and -not $chkLogo.Checked) { Show-Problem 'Tick at least one thing to extract.'; return }
    if (-not $outPath) { $outPath = Get-DefaultOut $nspPath; $outRow.Text.Text = $outPath }

    try { @{ keys = $keysPath } | ConvertTo-Json | Set-Content -LiteralPath $settingsFile -Encoding UTF8 } catch {}

    $argList = @($extractor, $nspPath, '--keys', $keysPath, '--out', $outPath, '--gui')
    if ($chkExefs.Checked) { $argList += '--exefs' }
    if ($chkRomfs.Checked) { $argList += '--romfs' }
    if ($chkLogo.Checked) { $argList += '--logo' }
    # With only "Logo" ticked, --logo alone would still extract everything.
    if ($chkLogo.Checked -and -not $chkExefs.Checked -and -not $chkRomfs.Checked) { $argList += '--only-logo' }

    $psi = New-Object System.Diagnostics.ProcessStartInfo
    $psi.FileName = $nodeCmd.Source
    $psi.Arguments = ($argList | ForEach-Object { Format-Arg $_ }) -join ' '
    $psi.UseShellExecute = $false
    $psi.CreateNoWindow = $true
    $psi.RedirectStandardOutput = $true
    $psi.RedirectStandardError = $false
    $psi.StandardOutputEncoding = [System.Text.Encoding]::UTF8

    $log.Clear()
    $bar.Value = 0
    $script:lastError = ''
    $script:cancelled = $false
    $btnOpen.Enabled = $false
    $status.Text = 'Reading the NSP...'
    Set-Busy $true
    try {
        $script:proc = [System.Diagnostics.Process]::Start($psi)
    } catch {
        Set-Busy $false
        $status.Text = 'Could not start Node.js.'
        Show-Problem $_.Exception.Message
        return
    }
    $script:task = $script:proc.StandardOutput.ReadLineAsync()
    $timer.Start()
}

function Complete-Extract {
    $timer.Stop()
    $script:proc.WaitForExit()
    $code = $script:proc.ExitCode
    $script:proc.Dispose()
    $script:proc = $null
    $script:task = $null
    Set-Busy $false
    if ($script:cancelled) {
        $status.Text = 'Cancelled. Files already written were left in the output folder.'
    } elseif ($code -eq 0) {
        $bar.Value = $bar.Maximum
        $status.Text = 'Finished.'
        $btnOpen.Enabled = $true
        $script:exitCode = 0
    } else {
        $status.Text = if ($script:lastError) { 'Failed: ' + $script:lastError } else { 'Failed. See the log below.' }
    }
    if ($AutoClose) { $form.Close() }
}

$timer.Add_Tick({
    # Drain every line that has already arrived, without blocking the window.
    while ($script:task -and $script:task.IsCompleted) {
        $line = $script:task.Result
        if ($null -eq $line) { Complete-Extract; return }
        if ($line -match '^@progress (\d+) (\d+)$') {
            $done = [double]$Matches[1]; $total = [double]$Matches[2]
            $frac = if ($total -gt 0) { $done / $total } else { 1 }
            $bar.Value = [int][Math]::Min(1000, [Math]::Floor($frac * 1000))
            $status.Text = ('{0:N0}%  -  {1} of {2}' -f [Math]::Floor($frac * 100), (Format-Size $done), (Format-Size $total))
        } else {
            if ($line -match 'ERROR:\s*(.*)$') { $script:lastError = $Matches[1] }
            $log.AppendText($line + "`r`n")
        }
        $script:task = $script:proc.StandardOutput.ReadLineAsync()
    }
})

$nspRow.Button.Add_Click({
    $d = New-Object System.Windows.Forms.OpenFileDialog
    $d.Title = 'Choose an NSP file'
    $d.Filter = 'Switch packages (*.nsp)|*.nsp|All files (*.*)|*.*'
    if ($d.ShowDialog($form) -eq 'OK') { Set-Nsp $d.FileName }
})
$keysRow.Button.Add_Click({
    $d = New-Object System.Windows.Forms.OpenFileDialog
    $d.Title = 'Choose your prod.keys file'
    $d.Filter = 'Key files (*.keys)|*.keys|All files (*.*)|*.*'
    if ($d.ShowDialog($form) -eq 'OK') { $keysRow.Text.Text = $d.FileName }
})
$outRow.Button.Add_Click({
    $d = New-Object System.Windows.Forms.FolderBrowserDialog
    $d.Description = 'Choose where the exefs and romfs folders should go'
    if ($outRow.Text.Text -and (Test-Path -LiteralPath $outRow.Text.Text)) { $d.SelectedPath = $outRow.Text.Text }
    if ($d.ShowDialog($form) -eq 'OK') { $outRow.Text.Text = $d.SelectedPath }
})

$btnExtract.Add_Click({ Start-Extract })
$btnCancel.Add_Click({
    if ($script:proc -and -not $script:proc.HasExited) {
        $script:cancelled = $true
        try { $script:proc.Kill() } catch {}
    }
})
$btnOpen.Add_Click({
    if (Test-Path -LiteralPath $outRow.Text.Text) { Start-Process explorer.exe (Format-Arg $outRow.Text.Text) }
})

# Drag an .nsp (or a .keys file) onto the window.
$form.Add_DragEnter({
    if ($_.Data.GetDataPresent([System.Windows.Forms.DataFormats]::FileDrop)) { $_.Effect = 'Copy' }
})
$form.Add_DragDrop({
    if ($script:proc) { return }
    foreach ($f in $_.Data.GetData([System.Windows.Forms.DataFormats]::FileDrop)) {
        if ($f -match '\.keys$') { $keysRow.Text.Text = $f } else { Set-Nsp $f }
    }
})

$form.Add_FormClosing({
    if ($script:proc -and -not $script:proc.HasExited) {
        $script:cancelled = $true
        try { $script:proc.Kill() } catch {}
    }
    $timer.Stop()
})

if ($Nsp -and -not $Out) { $outRow.Text.Text = Get-DefaultOut $Nsp }
if ($AutoStart) { $form.Add_Shown({ Start-Extract }) }

[void]$form.ShowDialog()
exit $script:exitCode
