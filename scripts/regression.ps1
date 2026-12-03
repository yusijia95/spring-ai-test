<#
.SYNOPSIS
    house-client-services 一键回归：依赖服务 → 编译+单测 → 启动 → 健康检查 → 冒烟 →（可选）RAG 评测 → 收尾。

.DESCRIPTION
    把 AGENTS.md 里散落的验证步骤串成一条命令，失败即停并打印原因，最后输出分段耗时表。
    退出码：0 全部通过（含 WARN）；1 有 FAIL。

    为什么不用 spring-boot:run：项目 Maven 跑在 Java 8 上，RunMojo 会因 class version 61 失败，
    必须 java -cp target\classes 启动（见 AGENTS.md）。

.PARAMETER SkipTests
    跳过 clean test，只 clean compile（改脚本/改文档时用，快很多）。

.PARAMETER SkipStart
    不起应用，只做依赖服务 + 编译 + 单测（CI 里想省时间时用）。

.PARAMETER IncludeChat
    追加一轮真实对话冒烟（"你好"），会消耗一次 LLM 调用；默认关闭。

.PARAMETER RagEval
    追加 RAG 检索层评测（RagEvalRunner，约 22s + DashScope embedding 费用）。

.PARAMETER AnswerEval
    追加 RAG 答案层评测（AnswerLayerEvalRunner，约 5 分钟、24 次 LLM 调用）。
    这是唯一会真调大模型的步骤，测引用正确率/要点命中/拒答率，默认关闭。

.PARAMETER KeepRunning
    结束后不杀应用进程（调试时用，需自己 Stop-Process）。

.PARAMETER ReadyTimeoutSec
    等应用 "Started HouseClientServicesApplication" 的超时秒数，默认 120。

.EXAMPLE
    .\scripts\regression.ps1

.EXAMPLE
    .\scripts\regression.ps1 -SkipTests -IncludeChat

.EXAMPLE
    .\scripts\regression.ps1 -RagEval

.EXAMPLE
    .\scripts\regression.ps1 -RagEval -AnswerEval
#>
[CmdletBinding()]
param(
    [switch]$SkipTests,
    [switch]$SkipStart,
    [switch]$IncludeChat,
    [switch]$RagEval,
    [switch]$AnswerEval,
    [switch]$KeepRunning,
    [int]$ReadyTimeoutSec = 120
)

# 原生命令（docker / mvnw / curl）会把进度写到 stderr，PS 5.1 在 Stop 模式下会把它当成异常。
# 所以这里统一用 Continue：失败一律靠退出码 + 显式 throw 判断。
$ErrorActionPreference = 'Continue'
$ProgressPreference = 'SilentlyContinue'

$root = Split-Path -Parent $PSScriptRoot
$module = 'house-client-services'
$moduleDir = Join-Path $root $module
$runLog = Join-Path $root 'run.log'
$mvnLog = Join-Path $root 'regression-mvn.log'
$appUrl = 'http://127.0.0.1:8085'
$utf8 = New-Object System.Text.UTF8Encoding($false)

$results = New-Object System.Collections.Generic.List[object]
$script:appProcess = $null
$script:token = $null

# ============================ 工具函数 ============================

function Write-Phase([string]$text) {
    Write-Host ""
    Write-Host "=== $text ===" -ForegroundColor Cyan
}

function Get-LogTail([string]$path, [int]$lines = 30) {
    if (-not (Test-Path $path)) { return '(无日志)' }
    return ((Get-Content $path -Tail $lines -Encoding UTF8 -ErrorAction SilentlyContinue) -join "`n")
}

function Add-Result([string]$name, [string]$state, [double]$seconds, [string]$note = '') {
    $results.Add([pscustomobject]@{ Step = $name; State = $state; Seconds = [math]::Round($seconds, 1); Note = $note })
    $color = 'Red'
    if ($state -eq 'PASS') { $color = 'Green' }
    elseif ($state -eq 'WARN') { $color = 'Yellow' }
    Write-Host ("  [{0}] {1}  {2}s  {3}" -f $state, $name, [math]::Round($seconds, 1), $note) -ForegroundColor $color
}

# 执行一个步骤：计时、捕获异常、记录结果。可选步骤失败只 WARN，其余失败向上抛。
function Invoke-Step {
    param(
        [Parameter(Mandatory)] [string]$Name,
        [Parameter(Mandatory)] [scriptblock]$Action,
        [switch]$Optional
    )
    $sw = [System.Diagnostics.Stopwatch]::StartNew()
    try {
        $note = & $Action
        $sw.Stop()
        Add-Result $Name 'PASS' $sw.Elapsed.TotalSeconds ([string]$note)
    } catch {
        $sw.Stop()
        if ($Optional) {
            Add-Result $Name 'WARN' $sw.Elapsed.TotalSeconds $_.Exception.Message
            Write-Host "    (可选步骤失败，继续)" -ForegroundColor DarkYellow
        } else {
            Add-Result $Name 'FAIL' $sw.Elapsed.TotalSeconds $_.Exception.Message
            throw
        }
    }
}

function Test-PortFree([int]$port) {
    $busy = netstat -ano | Select-String -Pattern ":$port\s" | Where-Object { $_ -match 'LISTENING' }
    return (-not $busy)
}

function Wait-DockerEngine([int]$timeoutSec) {
    $deadline = (Get-Date).AddSeconds($timeoutSec)
    while ((Get-Date) -lt $deadline) {
        $ver = & docker info --format '{{.ServerVersion}}' 2>$null
        if ($LASTEXITCODE -eq 0 -and $ver) { return $ver }
        Start-Sleep -Seconds 3
    }
    return $null
}

function Wait-ComposeHealthy([int]$timeoutSec) {
    $deadline = (Get-Date).AddSeconds($timeoutSec)
    $missing = @()
    while ((Get-Date) -lt $deadline) {
        $rows = & docker compose ps --format '{{.Service}}|{{.Status}}' 2>$null
        $missing = @()
        foreach ($svc in @('redis', 'pgvector')) {
            $line = ($rows | Where-Object { $_ -like "$svc|*" } | Select-Object -First 1)
            if (-not $line -or $line -notmatch 'healthy') { $missing += $svc }
        }
        if ($missing.Count -eq 0) { return (($rows) -join '; ') }
        Start-Sleep -Seconds 3
    }
    throw "依赖服务未在 $timeoutSec s 内 healthy：$($missing -join ', ')"
}

function Invoke-Http([string]$method, [string]$path, [hashtable]$headers = @{}, [string]$body = $null) {
    $params = @{ Uri = "$appUrl$path"; Method = $method; TimeoutSec = 20; ErrorAction = 'Stop' }
    if ($headers.Count -gt 0) { $params.Headers = $headers }
    if ($body) {
        $params.ContentType = 'application/json; charset=utf-8'
        $params.Body = [System.Text.Encoding]::UTF8.GetBytes($body)
    }
    return Invoke-RestMethod @params
}

function Write-Summary {
    Write-Host ""
    Write-Host '================ 回归结果 ================' -ForegroundColor White
    foreach ($r in $results) {
        $line = "  {0,-4} {1,-22} {2,6}s  {3}" -f $r.State, $r.Step, $r.Seconds, $r.Note
        $color = 'Red'
        if ($r.State -eq 'PASS') { $color = 'Green' } elseif ($r.State -eq 'WARN') { $color = 'Yellow' }
        Write-Host $line -ForegroundColor $color
    }
    $fail = @($results | Where-Object { $_.State -eq 'FAIL' }).Count
    $warn = @($results | Where-Object { $_.State -eq 'WARN' }).Count
    $total = 0.0
    foreach ($r in $results) { $total += $r.Seconds }
    Write-Host ("失败 {0} / 警告 {1} / 共 {2} 步 / 总耗时 {3}s" -f $fail, $warn, $results.Count, [math]::Round($total, 1)) `
        -ForegroundColor $(if ($fail -gt 0) { 'Red' } else { 'Green' })
    Write-Host '==========================================' -ForegroundColor White
}

# ============================ 主流程 ============================

Write-Host 'house-client-services 一键回归' -ForegroundColor White
Write-Host ("仓库: {0}" -f $root)
Write-Host ("模式: tests={0} start={1} chat={2} ragEval={3} answerEval={4}" -f (-not $SkipTests), (-not $SkipStart), [bool]$IncludeChat, [bool]$RagEval, [bool]$AnswerEval)

try {
    # ---------- 1. 依赖服务 ----------
    Write-Phase '1 依赖服务'
    Invoke-Step -Name 'docker 引擎' -Action {
        $ver = & docker info --format '{{.ServerVersion}}' 2>$null
        if ($LASTEXITCODE -eq 0 -and $ver) { return "已运行 $ver" }
        $exe = 'C:\Program Files\Docker\Docker\Docker Desktop.exe'
        if (-not (Test-Path $exe)) { throw 'Docker 未运行且未找到 Docker Desktop.exe' }
        Write-Host '  引擎未就绪，启动 Docker Desktop…' -ForegroundColor DarkGray
        Start-Process $exe | Out-Null
        $ver = Wait-DockerEngine 180
        if (-not $ver) { throw 'Docker 引擎 180s 内未就绪' }
        return "已启动 $ver"
    }

    Invoke-Step -Name 'compose up' -Action {
        Push-Location $root
        try {
            & docker compose up -d *> $null
            if ($LASTEXITCODE -ne 0) { throw 'docker compose up -d 失败（看 docker compose ps / logs）' }
        } finally { Pop-Location }
        return (Wait-ComposeHealthy 120)
    }

    if ($SkipStart) {
        Write-Host '  (-SkipStart：跳过启动之后的步骤)' -ForegroundColor DarkGray
    } else {
        # ---------- 2. 编译 + 单测 ----------
        Write-Phase '2 编译 + 单测'
        Invoke-Step -Name 'maven 构建' -Action {
            $goal = @('clean', 'test')
            if ($SkipTests) { $goal = @('clean', 'compile') }
            $mvnArgs = @('-o', '-pl', $module) + $goal
            Push-Location $root
            try {
                & .\mvnw.cmd @mvnArgs *> $mvnLog
                $code = $LASTEXITCODE
            } finally { Pop-Location }
            if ($code -ne 0) {
                $errs = @(Select-String -Path $mvnLog -Pattern 'ERROR.*\.java|Failures: [1-9]|BUILD FAILURE' |
                    Select-Object -Last 12 | ForEach-Object { $_.Line })
                throw ("mvn 退出码 $code`n" + ($errs -join "`n"))
            }
            $summary = @(Select-String -Path $mvnLog -Pattern 'Tests run: \d+, Failures: \d+, Errors: \d+, Skipped: \d+$' |
                Select-Object -Last 1 | ForEach-Object { $_.Line.Trim() })
            if ($summary.Count -gt 0) { return $summary[0] }
            return 'BUILD SUCCESS'
        }

        # ---------- 3. 启动应用 ----------
        Write-Phase '3 启动应用'
        Invoke-Step -Name '端口 8085 可用' -Action {
            if (-not (Test-PortFree 8085)) {
                throw '8085 已被占用：netstat -ano | findstr :8085 找 PID 停掉，或加 -SkipStart'
            }
            return '空闲'
        }

        Invoke-Step -Name 'classpath' -Action {
            $cpFile = Join-Path $moduleDir 'cp.txt'
            if (Test-Path $cpFile) { return "复用 cp.txt ($((Get-Item $cpFile).Length) bytes)" }
            Push-Location $root
            try {
                & .\mvnw.cmd -o -pl $module dependency:build-classpath '-Dmdep.outputFile=cp.txt' *> $mvnLog
                if ($LASTEXITCODE -ne 0) { throw '生成 cp.txt 失败' }
            } finally { Pop-Location }
            return '已生成 cp.txt'
        }

        Invoke-Step -Name 'java -cp 启动' -Action {
            $javaExe = 'java.exe'
            if (Test-Path 'D:\work\Java\jdk21\bin\java.exe') { $javaExe = 'D:\work\Java\jdk21\bin\java.exe' }
            elseif ($env:JAVA21_HOME) { $javaExe = Join-Path $env:JAVA21_HOME 'bin\java.exe' }
            $cp = 'target\classes;' + (Get-Content (Join-Path $moduleDir 'cp.txt') -Raw).Trim()
            # 故意开 JMX：IDE 的 Spring Boot 运行配置默认就是开的，而 JedisPool 的 commons-pool2
            # MXBean 撞名（MemoryConfig 里 setJmxEnabled(false) 修掉的那个）只在开 JMX 时才会打挂启动。
            # 回归用真实场景跑，才挡得住有人把那行删掉。
            $script:appProcess = Start-Process -FilePath $javaExe `
                -ArgumentList @('-Dfile.encoding=UTF-8', '-Dspring.jmx.enabled=true', '-cp', $cp, 'com.yusijia.houseclientservices.HouseClientServicesApplication') `
                -WorkingDirectory $moduleDir `
                -RedirectStandardOutput $runLog -RedirectStandardError (Join-Path $root 'run-err.log') `
                -NoNewWindow -PassThru
            $deadline = (Get-Date).AddSeconds($ReadyTimeoutSec)
            while ((Get-Date) -lt $deadline) {
                if ($script:appProcess.HasExited) {
                    throw ("应用启动后退出，code={0}`n{1}" -f $script:appProcess.ExitCode, (Get-LogTail $runLog 20))
                }
                if (Select-String -Path $runLog -Pattern 'Started HouseClientServicesApplication' -Quiet -ErrorAction SilentlyContinue) {
                    return "pid=$($script:appProcess.Id)"
                }
                Start-Sleep -Milliseconds 800
            }
            throw ("{0}s 内未见 Started HouseClientServicesApplication`n{1}" -f $ReadyTimeoutSec, (Get-LogTail $runLog 20))
        }

        # 三条就绪日志：旁路存储缺失只降级，所以按可选步骤处理
        Invoke-Step -Name '就绪日志' -Optional -Action {
            $missing = @()
            foreach ($pattern in @('Redis 记忆可用', 'RAG 知识库已就绪', '对话摘要库已就绪')) {
                if (-not (Select-String -Path $runLog -Pattern $pattern -Quiet)) { $missing += $pattern }
            }
            if ($missing.Count -gt 0) { throw ('缺少: ' + ($missing -join ' / ')) }
            return '三条齐全'
        }

        # ---------- 4. 健康检查 ----------
        Write-Phase '4 健康检查'
        Invoke-Step -Name '/health/live' -Action {
            $r = Invoke-Http GET '/api/health/live'
            if ($r.status -ne 'UP') { throw "status=$($r.status)" }
            return "UP uptime=$($r.uptimeSeconds)s"
        }

        Invoke-Step -Name '/health/ready' -Optional -Action {
            $r = Invoke-Http GET '/api/health/ready'
            if ($r.state -eq 'UP') { return 'UP（必需依赖全绿）' }
            throw "state=$($r.state)（503/DEGRADED 看 checks 明细）"
        }

        # ---------- 5. 冒烟（可选） ----------
        if ($IncludeChat) {
            Write-Phase '5 冒烟（登录 + 知识库列表 + 一轮对话）'
            Invoke-Step -Name '登录 agent1' -Action {
                $r = Invoke-Http POST '/api/auth/login' @{} '{"username":"agent1"}'
                if (-not $r.token) { throw '未返回 token' }
                $script:token = $r.token
                return 'token 已签发'
            }

            Invoke-Step -Name '知识库列表' -Action {
                $r = Invoke-Http GET '/api/agent/knowledge/documents' @{ Authorization = "Bearer $script:token" }
                return ("documents={0}" -f @($r).Count)
            }

            Invoke-Step -Name '对话流式返回' -Action {
                $dir = Join-Path $env:TEMP 'opencode'
                New-Item -ItemType Directory -Force -Path $dir | Out-Null
                $bodyFile = Join-Path $dir 'regression-chat.json'
                $outFile = Join-Path $dir 'regression-chat.out'
                [System.IO.File]::WriteAllText($bodyFile, '{"conversationId":"verify-regression","message":"你好"}', $utf8)
                cmd /c "curl.exe -s -N -X POST ""$appUrl/api/agent/chat"" -H ""Authorization: Bearer $script:token"" -H ""Content-Type: application/json; charset=utf-8"" --data-binary ""@$bodyFile"" > ""$outFile"""
                $bytes = 0
                if (Test-Path $outFile) { $bytes = (Get-Item $outFile).Length }
                if ($bytes -lt 8) { throw "响应为空（$bytes bytes）" }
                return "$bytes bytes"
            }

            Invoke-Step -Name '清理验证会话' -Optional -Action {
                $lua = "local n=0 for _,k in ipairs(redis.call('keys','chat:*verify-regression*')) do redis.call('del',k) n=n+1 end for _,k in ipairs(redis.call('keys','session:*verify-regression*')) do redis.call('del',k) n=n+1 end return n"
                & docker exec agent-redis redis-cli eval $lua 0 *> $null
                return '已删除 verify-regression 键'
            }
        }

        # ---------- 6. RAG 评测（可选） ----------
        if ($RagEval) {
            Write-Phase '6 RAG 检索层评测'
            Invoke-Step -Name 'RagEvalRunner' -Action {
                Push-Location $root
                try {
                    & .\mvnw.cmd -o -pl $module test '-Dtest=RagEvalRunner' '-DfailIfNoTests=false' *> $mvnLog
                    $code = $LASTEXITCODE
                } finally { Pop-Location }
                if ($code -ne 0) {
                    throw ("RagEvalRunner 失败，详见 $mvnLog`n" + (Get-LogTail $mvnLog 15))
                }
                $report = Join-Path $moduleDir 'target\rag-eval-report.md'
                $metrics = @(Select-String -Path $report -Pattern '引用正确率|拒答准备度|越权召回|过期文档召回' |
                    ForEach-Object { $_.Line.Trim() })
                return ($metrics -join '; ')
            }
        }

        # ---------- 7. 答案层评测（可选，真调 LLM） ----------
        if ($AnswerEval) {
            Write-Phase '7 RAG 答案层评测'
            Invoke-Step -Name 'AnswerLayerEvalRunner' -Action {
                Push-Location $root
                try {
                    & .\mvnw.cmd -o -pl $module test '-Dtest=AnswerLayerEvalRunner' '-DfailIfNoTests=false' *> $mvnLog
                    $code = $LASTEXITCODE
                } finally { Pop-Location }
                if ($code -ne 0) {
                    throw ("AnswerLayerEvalRunner 失败，详见 $mvnLog；逐题答案见 target\answer-eval 目录")
                }
                $report = Join-Path $moduleDir 'target\answer-eval-report.md'
                $metrics = @(Select-String -Path $report -Pattern '引用正确率|要点命中率|拒答/不冒充|泄露|禁用内容命中' |
                    ForEach-Object { $_.Line.Trim() })
                return ($metrics -join '; ')
            }
        }
    }
} catch {
    Write-Host ''
    Write-Host "回归中断: $($_.Exception.Message)" -ForegroundColor Red
    if ($script:appProcess -and -not $script:appProcess.HasExited -and -not $KeepRunning) {
        Stop-Process -Id $script:appProcess.Id -Force -ErrorAction SilentlyContinue
        Write-Host "已停止应用 pid=$($script:appProcess.Id)" -ForegroundColor DarkGray
    }
    Write-Summary
    exit 1
}

# ---------- 收尾 ----------
if ($script:appProcess -and -not $KeepRunning) {
    if (-not $script:appProcess.HasExited) {
        Stop-Process -Id $script:appProcess.Id -Force -ErrorAction SilentlyContinue
        Write-Host ''
        Write-Host "已停止应用 pid=$($script:appProcess.Id)（加 -KeepRunning 可保留）" -ForegroundColor DarkGray
    }
} elseif ($script:appProcess -and $KeepRunning) {
    Write-Host ''
    Write-Host "应用仍在运行 pid=$($script:appProcess.Id)，日志: $runLog" -ForegroundColor DarkGray
}

Write-Summary
exit 0
