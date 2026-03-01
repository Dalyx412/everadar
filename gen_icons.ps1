Add-Type -AssemblyName System.Drawing
$img = [System.Drawing.Image]::FromFile("icon.jpg")
$sizes = @{ "mdpi"=48; "hdpi"=72; "xhdpi"=96; "xxhdpi"=144; "xxxhdpi"=192 }

foreach ($k in $sizes.Keys) {
    $s = $sizes[$k]
    $bmp = New-Object System.Drawing.Bitmap($s, $s)
    $g = [System.Drawing.Graphics]::FromImage($bmp)
    $g.DrawImage($img, 0, 0, $s, $s)
    $g.Dispose()

    $dir = "app\src\main\res\mipmap-$k"
    if (!(Test-Path $dir)) { New-Item -ItemType Directory -Force -Path $dir }
    
    # Save standard and round icon (we use the same square-ish icon for both strictly as an override)
    $bmp.Save("$dir\ic_launcher.png", [System.Drawing.Imaging.ImageFormat]::Png)
    $bmp.Save("$dir\ic_launcher_round.png", [System.Drawing.Imaging.ImageFormat]::Png)
    $bmp.Dispose()
}

$img.Dispose()
# Also remove anydpi-v26 XML icons so Android defaults to these standard PNGs
$anyDpiDir = "app\src\main\res\mipmap-anydpi-v26"
if (Test-Path $anyDpiDir) {
    Remove-Item -Recurse -Force $anyDpiDir
}
# Remove the original webp files to prevent collision
Get-ChildItem -Path "app\src\main\res" -Recurse -Filter "ic_launcher*.webp" | Remove-Item -Force
