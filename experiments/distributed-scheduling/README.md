# Distributed scheduling experiments

Use JDK 21, the Maven wrapper, PowerShell and MySQL 8.0.46 in UTC. Python 3.9+ is optional for metrics. Run commands from the repository root. All multi-instance tests run JVMs on one host with a simulated upstream. Allow enough memory for Maven, Surefire, a coordinator, four workers and MySQL.

## Start an isolated database

The fixtures migrate tables, change channels and delete fixture rows. Use only an empty disposable schema with no other clients. Run one suite at a time. The JDBC guard accepts only loopback and the exact schema below. Set the password in the current process through your secret manager. The following example uses an interactive prompt and a new disposable container. Skip container creation if you already provisioned the dedicated schema and account.

```powershell
$env:TESSERA_IT_MYSQL_URL = 'jdbc:mysql://127.0.0.1:13306/tessera_p0_t7'
$env:TESSERA_IT_MYSQL_USER = 'scheduler_it'
$env:TESSERA_IT_MYSQL_PASSWORD = (Get-Credential -UserName $env:TESSERA_IT_MYSQL_USER -Message 'Disposable MySQL password').GetNetworkCredential().Password
$env:MYSQL_USER = $env:TESSERA_IT_MYSQL_USER
$env:MYSQL_PASSWORD = $env:TESSERA_IT_MYSQL_PASSWORD
$env:MYSQL_ROOT_PASSWORD = [guid]::NewGuid().ToString()
docker run --rm -d --name tessera-scheduling-it -p 127.0.0.1:13306:3306 -e MYSQL_ROOT_PASSWORD -e MYSQL_USER -e MYSQL_PASSWORD -e MYSQL_DATABASE=tessera_p0_t7 -e TZ=UTC mysql:8.0.46
docker exec tessera-scheduling-it mysqladmin ping -h 127.0.0.1
```

Repeat the ping until MySQL is ready. Flyway initializes the schema. Without the URL, JUnit skips all five methods.

## Run

```powershell
.\mvnw.cmd "-Dtest=DistributedSchedulingIntegrationTest" test
$run = './experiments/distributed-scheduling/run.ps1'
& $run -Suite T2
& $run -Suite T3
& $run -Suite T4
foreach ($group in 'T','S') {
    & $run -Suite T5 -Group $group -Workers 1
    foreach ($n in 1,2,4) {
        & $run -Suite T5 -Group $group -Workers $n -Rounds 3
    }
}
```

The first command is a smoke suite. The remaining commands select individual experiments. Each process run creates a unique ignored folder under `experiments/distributed-scheduling/runs/`. Inspect the coordinator and worker logs there. The AIMD test runs directly in JUnit.

T2 checks polling, T3 recovery, T4 concurrency and fairness, and T5 throughput. For T5, exclude the first warm-up per group and use the median of three rounds per worker count. Each round submits 36 jobs. Group T uses a channel cap of 4 and group S a cap of 16.

Pass completed B1, B2, S or T run directories to `python experiments/distributed-scheduling/metrics.py <directory> [<directory> ...]`. It checks settlement IDs and calculates tasks/s as 36 divided by seconds from scan opening to final consumption. Light-user queue wait runs from submission return to handoff claim. Nearest-rank P95 is the maximum of twelve samples.

## Clean up

After the workers exit, drop only the disposable schema. The commands below apply to the example container. For an existing server use its administrator to drop the same schema and verify the count is zero. Leave shared containers running.

```powershell
"DROP DATABASE tessera_p0_t7;" | docker exec -i tessera-scheduling-it sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot'
"SELECT COUNT(*) FROM information_schema.schemata WHERE schema_name='tessera_p0_t7';" | docker exec -i tessera-scheduling-it sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot'
docker stop tessera-scheduling-it
Remove-Item Env:MYSQL_ROOT_PASSWORD,Env:MYSQL_USER,Env:MYSQL_PASSWORD
Remove-Item Env:TESSERA_IT_MYSQL_URL,Env:TESSERA_IT_MYSQL_USER,Env:TESSERA_IT_MYSQL_PASSWORD
```

After interruption, discard the dedicated schema and recreate it before retrying. Keep generated logs local. Delete the run folders when no longer needed.
