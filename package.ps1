# ============================================================
#  生成「可直接拷到另一台机器运行」的发布包
#
#  产物：dist\stock-review-<日期>\
#          ├── stock-review-system-1.0.0.jar
#          ├── config\secret.properties.example   （模板，需自己填）
#          ├── start.bat                          （双击启动）
#          ├── 部署说明.txt
#          └── data\                              （空目录，数据写这里）
#
#  为什么需要它：直接拷 target 里的 jar 到另一台机器是跑不起来的——
#  那边没有 config\secret.properties，AI 和邮件都不可用，也不知道怎么启动。
#  这个脚本把「能跑起来的最小集合」打包。
#
#  用法（任选其一）：
#    右键 → 使用 PowerShell 运行
#    powershell -ExecutionPolicy Bypass -File package.ps1
# ============================================================

$ErrorActionPreference = "Stop"
# 用脚本自身位置作为根目录，避免从别处调用时路径错乱
$root = Split-Path -Parent $MyInvocation.MyCommand.Path
Set-Location $root

Write-Host "============================================"
Write-Host " 生成发布包"
Write-Host "============================================"
Write-Host ""

# ---------- 1. 找 maven ----------
$mvn = $null
$onPath = Get-Command mvn -ErrorAction SilentlyContinue
if ($onPath) {
    $mvn = $onPath.Source
} else {
    $candidates = @(
        "D:\Program Files\maven-mvnd-1.0.2-windows-amd64\mvn\bin\mvn.cmd",
        "D:\apache-maven-3.9.6\bin\mvn.cmd",
        "D:\maven\bin\mvn.cmd"
    )
    foreach ($c in $candidates) {
        if (Test-Path $c) { $mvn = $c; break }
    }
}
if (-not $mvn) {
    Write-Host "[错误] 找不到 mvn.cmd，请安装 Maven" -ForegroundColor Red
    Read-Host "按回车退出"
    exit 1
}

# ---------- 2. 打包 ----------
Write-Host "[1/4] 打包 jar ..." -ForegroundColor Cyan
& $mvn -DskipTests package
if ($LASTEXITCODE -ne 0) {
    Write-Host ""
    Write-Host "[错误] 打包失败。" -ForegroundColor Red
    Write-Host "最常见原因：服务正在运行，jar 文件被锁住。先停掉服务再试。" -ForegroundColor Yellow
    Read-Host "按回车退出"
    exit 1
}

$jar = Join-Path $root "target\stock-review-system-1.0.0.jar"
if (-not (Test-Path $jar)) {
    Write-Host "[错误] 找不到 jar：$jar" -ForegroundColor Red
    Read-Host "按回车退出"
    exit 1
}
$sizeMb = [math]::Round((Get-Item $jar).Length / 1MB, 1)
if ($sizeMb -lt 10) {
    Write-Host "[错误] jar 只有 ${sizeMb}MB，明显不完整（正常约 60MB）。" -ForegroundColor Red
    Write-Host "通常是打包被打断，试试 mvn clean package。" -ForegroundColor Yellow
    Read-Host "按回车退出"
    exit 1
}
Write-Host "      jar ${sizeMb}MB" -ForegroundColor DarkGray

# ---------- 3. 目录 ----------
$stamp = Get-Date -Format "yyyyMMdd"
$out = Join-Path $root "dist\stock-review-$stamp"
if (Test-Path $out) { Remove-Item $out -Recurse -Force }
New-Item -ItemType Directory -Path $out -Force | Out-Null
New-Item -ItemType Directory -Path (Join-Path $out "config") -Force | Out-Null
New-Item -ItemType Directory -Path (Join-Path $out "data") -Force | Out-Null

Write-Host "[2/4] 复制文件" -ForegroundColor Cyan
Copy-Item $jar $out
Copy-Item (Join-Path $root "config\secret.properties.example") (Join-Path $out "config")

# ---------- 4. start.bat ----------
Write-Host "[3/4] 生成 start.bat" -ForegroundColor Cyan

# 三条硬约束，缺一 cmd 就会把脚本解析成乱码命令：
#   1. 纯 ASCII 内容 —— 含中文时，文件编码与 cmd 的代码页（默认 GBK）不一致会乱码，
#      所以这里全部用英文输出，从根本上绕开编码问题
#   2. CRLF 行尾     —— 只用 LF 时 cmd 会把整个文件当成一行，报一堆
#                       「'xxx' 不是内部或外部命令」，这也是最容易被忽略的一条
#   3. 写入时显式指定行尾与编码 —— PowerShell 的 here-string 保留的是 LF
$startBatLines = @(
    '@echo off',
    'setlocal EnableExtensions',
    'cd /d "%~dp0"',
    '',
    'set "JAVA_EXE=java"',
    'if defined JAVA_HOME if exist "%JAVA_HOME%\bin\java.exe" set "JAVA_EXE=%JAVA_HOME%\bin\java.exe"',
    '',
    'if not exist "config\secret.properties" (',
    '  echo [WARN] config\secret.properties not found.',
    '  echo        For AI / email features, copy the template first:',
    '  echo            copy config\secret.properties.example config\secret.properties',
    '  echo.',
    '  echo        It will still start, just without AI and email.',
    '  echo.',
    '  timeout /t 5 >nul',
    ')',
    '',
    'echo.',
    'echo ============================================',
    'echo  Starting... open http://localhost:8088',
    'echo  Close this window to stop the service',
    'echo ============================================',
    'echo.',
    '',
    '"%JAVA_EXE%" -jar stock-review-system-1.0.0.jar --server.port=8088',
    '',
    'pause'
)
$startBat = ($startBatLines -join "`r`n") + "`r`n"
[System.IO.File]::WriteAllText((Join-Path $out "start.bat"), $startBat, [System.Text.Encoding]::GetEncoding("GBK"))

# ---------- 5. 说明 ----------
Write-Host "[4/4] 生成部署说明" -ForegroundColor Cyan
$readme = @"
股票复盘系统 - 部署说明
==========================================

一、准备
  1. 安装 JDK 17 或更高版本（命令行执行 java -version 能看到版本号即可）
     下载地址：https://adoptium.net/
  2. 确认 8088 端口没被其他程序占用

二、配置（可选，不配也能启动）
  1. 复制模板：
       copy config\secret.properties.example config\secret.properties

  2. 用记事本打开 config\secret.properties，按需填写：

     【AI 决策】DeepSeek 或火山方舟，二选一

       方案 A · DeepSeek
         sim.ai.base-url=https://api.deepseek.com/chat/completions
         sim.ai.model=deepseek-chat
         sim.ai.api-key=sk-你的Key

       方案 B · 火山方舟
         sim.ai.base-url=https://ark.cn-beijing.volces.com/api/v3/chat/completions
         sim.ai.model=doubao-seed-2-1-pro-260915
         sim.ai.api-key=你的火山Key

     【邮件通知】
         stock.mail.enabled=true
         stock.mail.to=收件邮箱
         spring.mail.host=smtp.qq.com
         spring.mail.port=587
         spring.mail.username=你的QQ邮箱
         spring.mail.password=授权码（不是登录密码）

  3. 改完配置只需重启，不用重新打包

三、启动
  双击 start.bat
  或命令行：java -jar stock-review-system-1.0.0.jar
  浏览器打开 http://localhost:8088

四、切换到火山方舟
  改 secret.properties 里这三行（三行必须一起改）：
     sim.ai.base-url=https://ark.cn-beijing.volces.com/api/v3/chat/completions
     sim.ai.model=doubao-seed-2-1-pro-260915
     sim.ai.api-key=你的火山Key

  注意事项：
    - model 必须跟着换。只改 url 不改 model 会报 404
    - 模型要先在 https://console.volcengine.com/ark 开通，否则也报 404
    - 豆包深度思考模型响应较慢，建议把 sim.ai.timeout-seconds 改成 60
    - 也可以用推理接入点 ID（形如 ep-2024xxxx），填在 model 那一行

五、数据备份
  全部数据在这一个文件里：
      data\stock-review.mv.db
  直接复制就是完整备份。H2 是 AUTO_SERVER 模式，服务运行中也能复制。

六、换机器 / 升级
  换机器：整个文件夹拷过去，data\ 一起拷就保留全部历史数据。
  升级：只替换 jar 文件，config\ 和 data\ 不用动。

七、排查
  启动后页面打不开
     看窗口报错，最常见是 8088 被占用。改 secret.properties 里的 server.port 换端口。

  AI 不工作
     登录模拟盘后访问：http://localhost:8088/api/sim/ai/test
     返回 ok=true 表示正常；configWarning 不为空说明 url 和 model 不匹配。

  收不到邮件
     用工具发 POST 请求到：http://localhost:8088/api/mail/test

  日志在哪
     logs\app.log，按天滚动，保留 14 天。
"@
# UTF-8 with BOM：记事本才能正确识别中文
[System.IO.File]::WriteAllText((Join-Path $out "部署说明.txt"), $readme, (New-Object System.Text.UTF8Encoding $true))

Write-Host ""
Write-Host "============================================" -ForegroundColor Green
Write-Host " 完成：$out" -ForegroundColor Green
Write-Host "============================================" -ForegroundColor Green
Write-Host ""
Write-Host "下一步：" -ForegroundColor Cyan
Write-Host "  1. 把整个文件夹拷到目标机器"
Write-Host "  2. 在目标机器上复制 config 模板并填配置"
Write-Host "  3. 双击 start.bat"
Write-Host ""
Read-Host "按回车退出"
