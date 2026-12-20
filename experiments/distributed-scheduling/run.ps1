param(
    [ValidateSet('T2','T3','T4','T5','All')] [string]$Suite = 'All',
    [ValidateSet('S','T')] [string]$Group = 'S',
    [ValidateSet(1,2,4)] [int]$Workers = 2,
    [ValidateRange(1,100)] [int]$Rounds = 1
)
$ErrorActionPreference = 'Stop'
if ($env:TESSERA_IT_MYSQL_URL -cnotmatch '^jdbc:mysql://127\.0\.0\.1:[0-9]+/tessera_p0_t7$' -or
    !$env:TESSERA_IT_MYSQL_USER -or !$env:TESSERA_IT_MYSQL_PASSWORD) {
    throw 'Set the isolated local MySQL variables described in README.md.'
}
$methods = @{
    T2 = '#boundedPollingAndFencing'
    T3 = '#recoveryAndConcurrentSettlement'
    T4 = '#saturatedResetGuard+fairness'
    T5 = '#scaling'
    All = ''
}
Push-Location "$PSScriptRoot/../.."
try {
    $wrapper = if ($env:OS -eq 'Windows_NT') { '.\mvnw.cmd' } else { './mvnw' }
    $selector = 'DistributedSchedulingIntegrationTest' + $methods[$Suite]
    $options = @("-Dtest=$selector", "-Dexperiment.group=$Group", "-Dexperiment.workers=$Workers")
    for ($i = 1; $i -le $Rounds; $i++) {
        & $wrapper -B @options test
        if ($LASTEXITCODE -ne 0) { throw "$Suite round $i failed" }
    }
} finally {
    Pop-Location
}
