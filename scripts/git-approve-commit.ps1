<#
.SYNOPSIS
    带用户审批闸门的 Git 提交脚本。

.DESCRIPTION
    每次提交前先展示改动、分支和提交说明，只有用户在交互终端里明确输入
    YES 批准后才执行 git add / git commit。
    如需推送远端，额外传入 -Push，并在提交完成后再次由用户输入 YES 批准。

    禁止在非交互环境（输入被重定向、无控制台）下使用；审批必须来自用户本人。

.EXAMPLE
    powershell -ExecutionPolicy Bypass -File scripts/git-approve-commit.ps1 -Message "修复 xxx"

.EXAMPLE
    powershell -ExecutionPolicy Bypass -File scripts/git-approve-commit.ps1 -Message "发布 x.y" -Push
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)]
    [ValidateNotNullOrEmpty()]
    [string]$Message,

    [switch]$Push
)

$ErrorActionPreference = 'Stop'
Set-Location (Split-Path -Parent $PSScriptRoot)

# 清掉可能被上层进程/自动化继承的审批令牌，审批只能由本脚本在用户输入后临时设置。
Remove-Item Env:WCX_USER_APPROVED_COMMIT -ErrorAction SilentlyContinue
Remove-Item Env:WCX_USER_APPROVED_PUSH -ErrorAction SilentlyContinue

function Fail([string]$Text) {
    Write-Host $Text -ForegroundColor Red
    exit 1
}

if (-not (Get-Command git -ErrorAction SilentlyContinue)) {
    Fail '找不到 git 命令。'
}

if (-not (Test-Path '.git')) {
    Fail '当前目录不是 Git 仓库根目录。'
}

if ([Console]::IsInputRedirected) {
    Fail '审批必须在交互终端里由用户手动输入，禁止通过重定向/脚本自动确认。'
}

$branch = (& git rev-parse --abbrev-ref HEAD 2>$null).Trim()
if ($LASTEXITCODE -ne 0 -or [string]::IsNullOrWhiteSpace($branch)) {
    Fail '读取当前分支失败。'
}
if ($branch -eq 'HEAD') {
    Fail '当前不在任何分支上，停止提交。'
}

$status = & git status --short
if (-not $status) {
    Fail '没有待提交的改动。'
}

Write-Host '========================================' -ForegroundColor Cyan
Write-Host ' Git 提交审批' -ForegroundColor Cyan
Write-Host '========================================' -ForegroundColor Cyan
Write-Host "当前分支: $branch"
Write-Host "提交说明: $Message"
Write-Host "目标操作: git add -A + git commit$(if ($Push) { ' + git push' } else { '' })"
Write-Host ''
Write-Host '--- 改动文件 ---' -ForegroundColor Yellow
$status | ForEach-Object { Write-Host $_ }
Write-Host ''
Write-Host '--- 改动统计 ---' -ForegroundColor Yellow
& git diff --stat
Write-Host ''
Write-Host '请用户确认是否批准本次提交。只有输入 YES 才会继续。' -ForegroundColor Yellow
$approval = (Read-Host '审批结果（YES / 其他取消）').Trim()
if ($approval -cne 'YES') {
    Fail '未获得用户审批，已取消，未执行任何 Git 写操作。'
}

& git add -A
if ($LASTEXITCODE -ne 0) {
    Fail 'git add 失败。'
}

if (-not (& git diff --cached --name-only)) {
    Fail '暂存区为空，取消提交。'
}

# git pre-commit 钩子只放行带审批令牌的提交；令牌只在用户输入 YES 后临时设置。
$env:WCX_USER_APPROVED_COMMIT = 'YES'
$commitExit = 1
try {
    & git commit -m $Message
    $commitExit = $LASTEXITCODE
} finally {
    Remove-Item Env:WCX_USER_APPROVED_COMMIT -ErrorAction SilentlyContinue
}
if ($commitExit -ne 0) {
    Fail 'git commit 未完成（可能被审批钩子或 Git 拒绝）；未产生推送。'
}

Write-Host ''
Write-Host "已提交: $(& git log -1 --oneline)" -ForegroundColor Green

if ($Push) {
    Write-Host ''
    Write-Host "准备推送分支 $branch 到 origin。" -ForegroundColor Yellow
    Write-Host 'Git 推送属于对外发布操作，需要再次确认。只有输入 YES 才会继续。' -ForegroundColor Yellow
    $pushApproval = (Read-Host '推送审批结果（YES / 其他取消）').Trim()
    if ($pushApproval -cne 'YES') {
        Write-Host '未获得推送审批，已保留本地提交，未推送远端。' -ForegroundColor Yellow
        exit 2
    }

    # git pre-push 钩子只放行带推送审批令牌的推送；令牌只在第二次输入 YES 后临时设置。
    $env:WCX_USER_APPROVED_PUSH = 'YES'
    $pushExit = 1
    try {
        & git push origin $branch
        $pushExit = $LASTEXITCODE
    } finally {
        Remove-Item Env:WCX_USER_APPROVED_PUSH -ErrorAction SilentlyContinue
    }
    if ($pushExit -ne 0) {
        Fail 'git push 未完成（可能被审批钩子或远端拒绝）；本地提交仍保留。'
    }
    Write-Host '推送完成。' -ForegroundColor Green
} else {
    Write-Host '未指定 -Push：仅完成本地提交，未推送到远端。' -ForegroundColor Yellow
    Write-Host 'tag、GitHub Release 与资产上传仍需单独获得用户明确审批。' -ForegroundColor Yellow
}
