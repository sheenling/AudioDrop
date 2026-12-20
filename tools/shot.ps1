# Rebuild-free screenshots during UI work.
#
#   powershell -ExecutionPolicy Bypass -File tools\shot.ps1 -Page 0
#
# Starts the agent on the given page, pins the window to a known position, captures it at native
# resolution and prints the PNG path (open it with the read tool). The app is left running so the
# next page can be captured without restarting; use -Kill to stop it.

param(
    [int]$Page = 0,
    [switch]$Kill,
    [string]$Out = "$env:TEMP\audiodrop-page$Page.png"
)

$ErrorActionPreference = 'Stop'

if ($Kill) {
    Stop-Process -Name audiodrop -Force -ErrorAction SilentlyContinue
    return
}

Add-Type -AssemblyName System.Drawing
Add-Type @"
using System;
using System.Runtime.InteropServices;
public class Shot {
    [DllImport("user32.dll")] public static extern bool SetProcessDpiAwarenessContext(IntPtr c);
    [DllImport("user32.dll")] public static extern bool SetWindowPos(IntPtr h, IntPtr a, int x, int y, int w, int ht, uint f);
    [DllImport("user32.dll")] public static extern bool GetWindowRect(IntPtr h, out RECT r);
    [DllImport("user32.dll")] public static extern bool GetClientRect(IntPtr h, out RECT r);
    [DllImport("user32.dll")] public static extern bool ClientToScreen(IntPtr h, ref POINT p);
    [StructLayout(LayoutKind.Sequential)] public struct RECT { public int L, T, R, B; }
    [StructLayout(LayoutKind.Sequential)] public struct POINT { public int X, Y; }
}
"@
[Shot]::SetProcessDpiAwarenessContext([IntPtr](-4)) | Out-Null

Stop-Process -Name audiodrop -Force -ErrorAction SilentlyContinue
Start-Sleep -Milliseconds 400

$exe = Join-Path $PSScriptRoot '..\desktop\app\out\build\release\audiodrop.exe'
$proc = Start-Process -FilePath $exe -ArgumentList '--page', $Page -PassThru
Start-Sleep -Seconds 3
$proc.Refresh()
if ($proc.HasExited) { throw "audiodrop exited with $($proc.ExitCode)" }

# Keep the window size the app picked for the current DPI; only move it so the capture is stable.
[Shot]::SetWindowPos($proc.MainWindowHandle, [IntPtr](-1), 40, 40, 0, 0, 0x0001 -bor 0x0040) | Out-Null
Start-Sleep -Milliseconds 700

# Capture the client area only: the outer rect includes the invisible DWM resize border, which
# shows the desktop behind the window and makes the frame look torn.
$c = New-Object Shot+RECT
[Shot]::GetClientRect($proc.MainWindowHandle, [ref]$c) | Out-Null
$p = New-Object Shot+POINT
[Shot]::ClientToScreen($proc.MainWindowHandle, [ref]$p) | Out-Null

$bmp = New-Object System.Drawing.Bitmap(($c.R - $c.L), ($c.B - $c.T))
$g = [System.Drawing.Graphics]::FromImage($bmp)
$g.CopyFromScreen($p.X, $p.Y, 0, 0, $bmp.Size)
$bmp.Save($Out, [System.Drawing.Imaging.ImageFormat]::Png)
$g.Dispose()
$bmp.Dispose()

Write-Host $Out
