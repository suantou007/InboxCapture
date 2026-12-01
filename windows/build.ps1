param(
    [string]$EngineArchive,
    [string]$Output,
    [string]$WebViewPackage
)
$ErrorActionPreference = 'Stop'
$project = (Get-Item -LiteralPath $PSScriptRoot).Parent.FullName
if (!$EngineArchive) { $EngineArchive = Join-Path $project 'build/syncthing-windows-amd64-v2.1.7.zip' }
if (!$Output) { $Output = Join-Path $project 'build/windows-desktop/灵感电脑版.exe' }
$Output = [IO.Path]::GetFullPath($Output)
$folder = [IO.Path]::GetDirectoryName($Output)
$null = [IO.Directory]::CreateDirectory($folder)
$archiveHash = '3ce7da770f546a8d02b65b2e7ee31f2a3b8b7c3f990ede045590cca4172ecfe1'
if ((Get-FileHash -LiteralPath $EngineArchive -Algorithm SHA256).Hash -ne $archiveHash) {
    throw '请使用 Syncthing v2.1.7 的官方 Windows amd64 ZIP。'
}
$build = Join-Path $project ('build/desktop-' + [guid]::NewGuid().ToString('N'))
$null = [IO.Directory]::CreateDirectory($build)
$webViewVersion = '1.0.3537.50'
if (!$WebViewPackage) { $WebViewPackage = Join-Path $project "build/microsoft.web.webview2.$webViewVersion.nupkg" }
if (!(Test-Path -LiteralPath $WebViewPackage)) {
    Invoke-WebRequest "https://api.nuget.org/v3-flatcontainer/microsoft.web.webview2/$webViewVersion/microsoft.web.webview2.$webViewVersion.nupkg" -OutFile $WebViewPackage
}
if ((Get-FileHash -LiteralPath $WebViewPackage -Algorithm SHA256).Hash -ne '5EA526BBD728ADDA0DA4D31219267E96460494A427E4894C4E09D9F320F4B9AA') {
    throw 'WebView2 SDK 校验失败。'
}
Add-Type -AssemblyName System.IO.Compression.FileSystem
$sdk = [IO.Compression.ZipFile]::OpenRead($WebViewPackage)
$webResources = @()
$webReferences = @()
try {
    foreach ($entry in @('lib/net462/Microsoft.Web.WebView2.Core.dll', 'lib/net462/Microsoft.Web.WebView2.WinForms.dll',
            'runtimes/win-x64/native/WebView2Loader.dll','LICENSE.txt','NOTICE.txt')) {
        $name = [IO.Path]::GetFileName($entry)
        $path = Join-Path $build $name
        [IO.Compression.ZipFileExtensions]::ExtractToFile($sdk.GetEntry($entry),$path)
        $webResources += "/resource:$path,websdk.$name"
        if ($entry.StartsWith('lib/')) { $webReferences += "/reference:$path" }
    }
} finally { $sdk.Dispose() }
$icon = Join-Path $build 'lingan.ico'
$png = [IO.File]::ReadAllBytes((Join-Path $project 'res/mipmap-xxxhdpi/ic_launcher.png'))
$width = ([int]$png[18] * 256) + $png[19]
$height = ([int]$png[22] * 256) + $png[23]
if ($width -gt 256 -or $height -gt 256) { throw '应用图标尺寸超出 ICO 限制。' }
$writer = [IO.BinaryWriter]::new([IO.File]::Create($icon))
try {
    $writer.Write([uint16]0); $writer.Write([uint16]1); $writer.Write([uint16]1)
    $writer.Write([byte]($width % 256)); $writer.Write([byte]($height % 256))
    $writer.Write([uint16]0); $writer.Write([uint16]1); $writer.Write([uint16]32)
    $writer.Write([uint32]$png.Length); $writer.Write([uint32]22); $writer.Write($png)
} finally { $writer.Dispose() }
$compiler = Join-Path $env:windir 'Microsoft.NET/Framework64/v4.0.30319/csc.exe'
$tempExe = Join-Path $build 'LinganDesktop.exe'
$compileArgs = @('/nologo','/target:winexe','/platform:x64','/optimize+','/utf8output','/codepage:65001',
    "/out:$tempExe","/win32icon:$icon","/resource:$EngineArchive,engine.zip",
    ('/resource:'+(Join-Path $PSScriptRoot 'Web/index.html')+',index.html'),
    '/reference:System.Core.dll','/reference:System.Windows.Forms.dll','/reference:System.Drawing.dll',
    '/reference:System.Web.Extensions.dll','/reference:System.IO.Compression.dll',
    '/reference:System.Xml.dll')
$sources = Get-ChildItem -LiteralPath $PSScriptRoot -Filter '*.cs' -File | ForEach-Object FullName
& $compiler @compileArgs @webReferences @webResources @sources
if ($LASTEXITCODE -ne 0) { throw '电脑版编译失败。' }
Copy-Item -LiteralPath $tempExe -Destination $Output
Get-Item -LiteralPath $Output | Select-Object FullName,Length
