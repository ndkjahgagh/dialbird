$ErrorActionPreference = "Stop"
$builder = Join-Path $PSScriptRoot "build-msix.ps1"
$tokens = $null
$errors = $null
$ast = [System.Management.Automation.Language.Parser]::ParseFile($builder, [ref]$tokens, [ref]$errors)
if ($errors.Count) { throw "$errors" }
$builderText = [IO.File]::ReadAllText($builder)
foreach ($retired in @("Test-ReleaseArchiveMedia", "Find-ForbiddenMarkersInFile", "Publish-VerifiedOutputs")) {
    if ($builderText -match [regex]::Escape($retired)) {
        throw "Retired duplicate helper '$retired' must not reappear in build-msix.ps1"
    }
}
# Load only the two helper functions so no certificate store or signer is used.
foreach ($name in @("Invoke-DialbirdSignTool", "Get-DialbirdSigningStore")) {
    $definition = $ast.Find({
        param($node)
        $node -is [System.Management.Automation.Language.FunctionDefinitionAst] -and $node.Name -eq $name
    }, $false)
    if (-not $definition) { throw "Missing signing helper $name" }
    . ([scriptblock]::Create($definition.Extent.Text))
}

$testRoot = Join-Path ([IO.Path]::GetTempPath()) ("dialbird-package-" + [Guid]::NewGuid().ToString("N"))
New-Item -ItemType Directory -Path $testRoot | Out-Null
try {
    $archive = Join-Path $testRoot "materials.zip"
    [IO.File]::WriteAllText($archive, "original source material")
    $digest = (Get-FileHash -LiteralPath $archive).Hash
    $release = @{
        ReleaseSourceMaterialsZip = $archive
        ReleaseSourceMaterialsSha256 = $digest
        ReleaseSourceUrl = "https://example.invalid/materials.zip"
    }
    foreach ($destination in @($archive, (Join-Path $testRoot "MATERIALS.ZIP"))) {
        foreach ($option in @("OutputPortableZipPath", "OutputMsixPath")) {
            $outputs = @{ $option = $destination }
            try {
                & $builder @release @outputs
                throw "Expected an input/output path conflict"
            } catch {
                if ("$_" -notmatch "Use distinct paths") { throw }
            }
            if ((Get-FileHash -LiteralPath $archive).Hash -ne $digest) { throw "Companion overwritten" }
        }
    }

    $stub = Join-Path $testRoot "launcher.exe"
    [IO.File]::WriteAllText($stub, "fixture")
    $signToolExe = {
        $script:signerArgs = @($args)
        $script:LASTEXITCODE = 0
    }
    foreach ($mode in @("Pfx", "Temporary", "Thumbprint", "Azure")) {
        foreach ($requested in @("LocalMachine", "CurrentUser")) {
            $storeThumb = if ($mode -eq "Thumbprint") { "ab" * 20 } else { "" }
            $scope = Get-DialbirdSigningStore -StoreThumbprint $storeThumb -RequestedScope $requested
            $sign = @{ FilePath = $stub; StoreScope = $scope; Thumbprint = "ab" * 20 }
            if ($mode -eq "Azure") {
                $sign.AzureDlibPath = "fixture.dll"
                $sign.AzureMetadataPath = "metadata.json"
            }
            $script:signerArgs = @()
            Invoke-DialbirdSignTool @sign
            $expectedMachine = $mode -eq "Thumbprint" -and $requested -eq "LocalMachine"
            if (($script:signerArgs -contains "/sm") -ne $expectedMachine -or $script:signerArgs[-1] -ne $stub) {
                throw "Wrong signer arguments for $mode / $requested"
            }
        }
    }
    Write-Host "Windows packaging checks passed (4 path conflicts and 8 mocked signing combinations)."
} finally {
    # Both files are fixtures created in this test's private, empty directory.
    foreach ($name in @("materials.zip", "launcher.exe")) {
        [IO.File]::Delete((Join-Path $testRoot $name))
    }
    [IO.Directory]::Delete($testRoot)
}

# Expected, caught builder rejections set LASTEXITCODE in the calling shell.
# Report success only after every assertion and the fixture cleanup have completed.
exit 0
