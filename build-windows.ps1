# Compila Download Any para Windows x86_64 en modo release autocontenido
# (con yt-dlp.exe y ffmpeg.exe embebidos dentro del .exe final).
#
# Uso directo: click derecho -> "Ejecutar con PowerShell"
# O doble click en "build-windows.bat" (ejecuta este mismo script con ExecutionPolicy Bypass).

$ErrorActionPreference = "Stop"
$RootDir = $PSScriptRoot
Set-Location -Path $RootDir

function Pause-BeforeExit {
    Write-Host ""
    try {
        Read-Host "Presiona Enter para cerrar" | Out-Null
    } catch {
        # Ignorar si se ejecuta sin consola interactiva
    }
}

try {
    Write-Host "==============================================" -ForegroundColor Cyan
    Write-Host "  Download Any - Compilador para Windows x64  " -ForegroundColor Cyan
    Write-Host "==============================================" -ForegroundColor Cyan
    Write-Host ""

    # 1. Asegurar cargo en PATH
    $CargoBin = Join-Path $env:USERPROFILE ".cargo\bin"
    if ((Test-Path $CargoBin) -and ($env:PATH -notlike "*$CargoBin*")) {
        $env:PATH = "$CargoBin;$env:PATH"
    }

    if (-not (Get-Command cargo -ErrorAction SilentlyContinue)) {
        Write-Host "[ERROR] No se encontro Rust (cargo) instalado." -ForegroundColor Red
        Write-Host "Instala Rust desde https://rustup.rs o ejecuta en PowerShell:" -ForegroundColor Yellow
        Write-Host "  winget install --id Rustlang.Rustup" -ForegroundColor White
        Write-Host "Luego cierra y vuelve a abrir este script." -ForegroundColor Yellow
        exit 1
    }

    $RustVersion = (& rustc --version)
    Write-Host "[1/5] Toolchain detectado: $RustVersion" -ForegroundColor Green

    # 2. Localizar fxc.exe del Windows SDK (requerido por GPUI D3D11 en release)
    if (-not $env:GPUI_FXC_PATH) {
        $KitRoots = @(
            "${env:ProgramFiles(x86)}\Windows Kits\10\bin",
            "${env:ProgramFiles}\Windows Kits\10\bin"
        )
        $FxcCandidate = $null
        foreach ($KitRoot in $KitRoots) {
            if (Test-Path $KitRoot) {
                $FxcCandidate = Get-ChildItem -Path $KitRoot -Recurse -Filter "fxc.exe" -ErrorAction SilentlyContinue |
                    Where-Object { $_.FullName -match '[\\/]x64[\\/]fxc\.exe$' } |
                    Sort-Object FullName -Descending |
                    Select-Object -First 1
                if ($FxcCandidate) { break }
            }
        }

        if ($FxcCandidate) {
            $env:GPUI_FXC_PATH = $FxcCandidate.FullName
            Write-Host "[2/5] Windows SDK fxc.exe encontrado: $($env:GPUI_FXC_PATH)" -ForegroundColor Green
        } else {
            Write-Host "[AVISO] No se encontro fxc.exe en las rutas estandar de Windows Kits." -ForegroundColor Yellow
            Write-Host "        Si falla la compilacion de shaders, instala 'Visual Studio Build Tools'" -ForegroundColor Yellow
            Write-Host "        con el workload 'Desarrollo para el escritorio con C++' + Windows 10/11 SDK." -ForegroundColor Yellow
        }
    } else {
        Write-Host "[2/5] Usando GPUI_FXC_PATH: $($env:GPUI_FXC_PATH)" -ForegroundColor Green
    }

    # 3. Verificar o descargar yt-dlp.exe, qjs.exe y ffmpeg-bundle empaquetados
    $VendorWin = Join-Path $RootDir "vendor\bin\windows-x86_64"
    $YtDlpExe = Join-Path $VendorWin "yt-dlp.exe"
    $QjsExe = Join-Path $VendorWin "qjs.exe"
    $FfmpegExe = Join-Path $VendorWin "ffmpeg-bundle\bin\ffmpeg.exe"
    $FfprobeExe = Join-Path $VendorWin "ffmpeg-bundle\bin\ffprobe.exe"

    if (-not (Test-Path $YtDlpExe) -or -not (Test-Path $QjsExe) -or -not (Test-Path $FfmpegExe) -or -not (Test-Path $FfprobeExe)) {
        Write-Host "[3/5] Descargando yt-dlp.exe, qjs.exe y ffmpeg/ffprobe..." -ForegroundColor Cyan
        & (Join-Path $RootDir "scripts\fetch-binaries.ps1")
        if ($LASTEXITCODE -ne 0) {
            throw "Fallo la descarga de binarios con codigo $LASTEXITCODE"
        }
    } else {
        Write-Host "[3/5] Binarios de Windows ya presentes en vendor\bin\windows-x86_64\" -ForegroundColor Green
    }

    # 4. Compilar binario release
    Write-Host "[4/5] Compilando release para Windows (la primera vez puede tardar unos minutos)..." -ForegroundColor Cyan
    & cargo build --release
    if ($LASTEXITCODE -ne 0) {
        throw "cargo build --release fallo con codigo $LASTEXITCODE"
    }

    $BuiltExe = Join-Path $RootDir "target\release\download-any.exe"
    if (-not (Test-Path $BuiltExe)) {
        throw "No se encontro el ejecutable compilado en $BuiltExe"
    }

    $DistDir = Join-Path $RootDir "dist"
    New-Item -ItemType Directory -Force -Path $DistDir | Out-Null
    $FinalExe = Join-Path $DistDir "download-any-windows-x86_64.exe"
    Copy-Item -Path $BuiltExe -Destination $FinalExe -Force

    # 5. Verificar runtime autocontenido
    Write-Host "[5/5] Verificando binario autocontenido (--check-runtime)..." -ForegroundColor Cyan
    & $FinalExe --check-runtime
    if ($LASTEXITCODE -ne 0) {
        Write-Host "[AVISO] --check-runtime devolvio codigo $LASTEXITCODE" -ForegroundColor Yellow
    }

    $SizeMB = [Math]::Round((Get-Item $FinalExe).Length / 1MB, 1)
    Write-Host ""
    Write-Host "==============================================" -ForegroundColor Green
    Write-Host "  LISTO! Ejecutable generado correctamente" -ForegroundColor Green
    Write-Host "  Archivo: $FinalExe ($SizeMB MB)" -ForegroundColor Green
    Write-Host "==============================================" -ForegroundColor Green

    # Abrir el Explorador seleccionando el .exe generado
    Start-Process explorer.exe "/select,`"$FinalExe`""
} catch {
    Write-Host ""
    Write-Host "[ERROR] $($_.Exception.Message)" -ForegroundColor Red
    exit 1
} finally {
    Pause-BeforeExit
}
