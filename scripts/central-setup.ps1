# One-time setup to publish on Maven Central. Run it on your own computer, in PowerShell.
# It creates the signing key, publishes its public half and stores what the release workflow needs
# as secrets of a GitHub environment that asks for your approval. It never shows a secret.
# Needs: Git for Windows (it includes gpg) and the GitHub CLI (gh) with your session open.
param([string]$Repo = 'carlosfuentesdev/pgpreview', [string]$Environment = 'maven-central')
$ErrorActionPreference = 'Stop'

function Read-Hidden([string]$Prompt) {
  $s = Read-Host $Prompt -AsSecureString
  $p = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($s)
  try { [Runtime.InteropServices.Marshal]::PtrToStringBSTR($p) } finally { [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($p) }
}
# Runs a program with this text as its input, so that it is not in the list of processes.
function Invoke-WithInput([string]$File, [string]$Arguments, [string]$Text) {
  $i = New-Object Diagnostics.ProcessStartInfo $File, $Arguments
  $i.UseShellExecute = $false; $i.RedirectStandardInput = $true; $i.RedirectStandardOutput = $true; $i.RedirectStandardError = $true
  # The gpg of Git for Windows wants /c/Users/... and not C:\Users\...
  $i.EnvironmentVariables['GNUPGHOME'] = '/' + $script:gnupg.Substring(0, 1).ToLower() + $script:gnupg.Substring(2).Replace('\', '/')
  $p = [Diagnostics.Process]::Start($i)
  $errors = $p.StandardError.ReadToEndAsync()
  $bytes = (New-Object Text.UTF8Encoding $false).GetBytes($Text)
  $p.StandardInput.BaseStream.Write($bytes, 0, $bytes.Length); $p.StandardInput.Close()
  $out = $p.StandardOutput.ReadToEnd(); $p.WaitForExit()
  if ($p.ExitCode -ne 0) { throw "$([IO.Path]::GetFileName($File)) failed: $($errors.Result)" }
  $out
}

$gh = (Get-Command gh).Source
$gpg = @("$env:ProgramFiles\Git\usr\bin\gpg.exe", "$env:LOCALAPPDATA\Programs\Git\usr\bin\gpg.exe") | Where-Object { Test-Path $_ } | Select-Object -First 1
if (-not $gpg) { throw 'gpg was not found. Install Git for Windows.' }
$me = & $gh api user | ConvertFrom-Json
if ($LASTEXITCODE -ne 0) { throw 'Run "gh auth login" first.' }

Write-Host "`n1/4  Signing key. Choose a passphrase and keep it in your password manager."
do {
  $pass = Read-Hidden 'Passphrase (at least 12 characters)'
  $again = Read-Hidden 'The same passphrase again'
  $ok = $pass.Length -ge 12 -and $pass -ceq $again
  if (-not $ok) { Write-Host 'They are different or too short.' }
} until ($ok)

$gnupg = Join-Path ([IO.Path]::GetTempPath()) ([Guid]::NewGuid())
New-Item -ItemType Directory $gnupg | Out-Null
try {
  $who = "$($me.name) <$($me.id)+$($me.login)@users.noreply.github.com>"
  $common = '--batch --yes --quiet --pinentry-mode loopback'
  Invoke-WithInput $gpg "$common --passphrase-fd 0 --quick-gen-key `"$who`" rsa4096 sign 3y" $pass | Out-Null
  $list = Invoke-WithInput $gpg '--batch --with-colons --list-keys' ''
  $id = ($list -split "`n" | Where-Object { $_ -like 'fpr:*' } | Select-Object -First 1).Split(':')[9]
  $public = Invoke-WithInput $gpg "--batch --armor --export $id" ''
  $private = Invoke-WithInput $gpg "$common --passphrase-fd 0 --armor --export-secret-keys $id" $pass

  $copy = Join-Path ([Environment]::GetFolderPath('MyDocuments')) "pgpreview-signing-key-$($id.Substring(32)).asc"
  [IO.File]::WriteAllText($copy, $private)
  Write-Host "     Key $id created. Encrypted copy: $copy"

  Write-Host '2/4  Publishing the public half on keyserver.ubuntu.com'
  Invoke-RestMethod -Method Post -Uri 'https://keyserver.ubuntu.com/pks/add' -Body @{ keytext = $public } | Out-Null

  Write-Host '3/4  User token of Maven Central (https://central.sonatype.com/usertoken). It is not shown.'
  $user = Read-Hidden 'Username of the token'
  $token = Read-Hidden 'Password of the token'
  if (-not $user -or -not $token) { throw 'Both are needed.' }

  Write-Host "4/4  Storing the four secrets in the environment $Environment of $Repo"
  $body = @{ reviewers = @(@{ type = 'User'; id = $me.id }) } | ConvertTo-Json -Depth 4 -Compress
  Invoke-WithInput $gh "api --silent -X PUT repos/$Repo/environments/$Environment --input -" $body | Out-Null
  $secrets = [ordered]@{ MAVEN_GPG_KEY = $private; MAVEN_GPG_PASSPHRASE = $pass; CENTRAL_USERNAME = $user; CENTRAL_PASSWORD = $token }
  foreach ($name in $secrets.Keys) { Invoke-WithInput $gh "secret set $name --repo $Repo --env $Environment" $secrets[$name] | Out-Null }
  & $gh secret list --repo $Repo --env $Environment
  Write-Host "`nDone. Every release will wait for your approval."
} finally {
  try { Invoke-WithInput "$(Split-Path $gpg)\gpgconf.exe" '--kill all' '' | Out-Null } catch { }
  Remove-Item -Recurse -Force $gnupg -ErrorAction SilentlyContinue
}
