# P4-T09 trimmed run summaries

The raw logs were produced in `/tmp/p4t09` and are copied to `logs/` in this folder (review T09 F7). This file keeps the summary lines. SHA-256 of each raw log:

```
5a370f6c4c87654e66107602524c26fb393ed7dc34f8d80d3a19cca4ebdb18e4  gate-a-full.log
c853b2b7258d60cf75841ed00fcd7107aef4bd0c116a75956fcc87ee130f2409  gate-b-multi-instance.log
d8c140c8dd2c1523e22cec09518600ca7610b915137e5610764a160d6b1b2aa1  s1-regression.log
e97eb32b1b1b1265d421fe86136f5cefe891ace9f5becf0f21bc36e992548c66  s2-fixed-repeat20.log
fd00a6d1eb7124fbb78283cb3d6e12cea0eb2a29215f89ffd6bb6fa9d72720f1  s2-fixed-repeat200-load.log
d95a085a71e7921bdc691331820109cb23d37c0ab5392b25e655c265529afa48  s2-isolation-repeat20.log
b9c9a248e4b610c183323be985351256bd7b69654e03657a32e7c18e0e438483  s2-module-load-1.log
b8f84a6604d1f7ba611e04b8db1451e68a324fa61b2ffa144dd4a2290068c9d7  s2-module-load-2.log
1c6265f7e4cd15fc12dc93160ac7884a19909015e629774f14fcdb5c93234abe  s2-module-load-3.log
56082e920227a416bf19b7e6242f1849e21aeb74e04b979a556bdcb884b9415a  s2-module-load-4.log
fadeb5d08ef33f1b21867bb0ea5bec9744bd0f7bc4cab6f5c8fa572856905411  s2-module-load-5.log
0160fd017086f10251d9d4b50d37a5012a4cd2493630295326716a3353866cda  s2-unfixed-repeat200-load.log
d8c140c8dd2c1523e22cec09518600ca7610b915137e5610764a160d6b1b2aa1  s1-regression.log
26f53d99b4d7251e2731050a4293fa0564286f73d3cd777a4dbf8aa928f6a6af  s1a-green.log
f6227507005c2ec73ffdb0dad6396184ce059dc8f68cf9214c5993045324af5c  s1ac-mutation-nothreadcontext.log
da7155790ee01e1b35862ffeafa1879832f8b29ec0ba7de69571490d83bc6155  s1b-green.log
651839a4ba590e26b6b58734dfecc9fe0b8bab4efb39ca26b382856db65deb5d  s1b-mutation-no-disarm.log
001f5589c228914a96b02c8ad2670e95fbfd5420b909d5b0f2b36a23c001557a  s1c-green.log
4eb8ef0cfaf1bd93008a5c6c0692d321206e6cf491c2d86d0fd611bb8a09f85f  s1d-mutation-nocapacity.log
45c929097741a0e3881f65c4214c86dc27fe38d27185b6297fb20eede90c897c  s1d-run1.log
79685f202b6da9ebb2c2a17e51572bbb28fa4b0896ca883b2d9c10ad7f1031b2  s3-docker-precheck.log
```

## Gate meta
```
start 2026-12-03T16:35:57Z
exit 0
end 2026-12-03T17:02:12Z wall 1575s
start 2026-12-03T17:05:36Z
exit 0
end 2026-12-03T17:09:46Z wall 250s
#!/bin/bash
cd /home/agentuser/a2a-java
S=$(date +%s)
echo "start $(date -u +%FT%TZ)" > /tmp/p4t09/gate-a.meta
mvn -B -ntp clean install > /tmp/p4t09/gate-a-full.log 2>&1
echo "exit $?" >> /tmp/p4t09/gate-a.meta
echo "end $(date -u +%FT%TZ) wall $(( $(date +%s) - S ))s" >> /tmp/p4t09/gate-a.meta
#!/bin/bash
cd /home/agentuser/a2a-java
S=$(date +%s)
echo "start $(date -u +%FT%TZ)" > /tmp/p4t09/gate-b.meta
mvn -B -ntp -pl extras/queue-manager-replicated/tests-multi-instance/tests -am -Dtest='Phase3AuthorityMultiInstanceTest,Phase4CrossNodeMultiInstanceTest' -Dsurefire.failIfNoSpecifiedTests=false verify > /tmp/p4t09/gate-b-multi-instance.log 2>&1
echo "exit $?" >> /tmp/p4t09/gate-b.meta
echo "end $(date -u +%FT%TZ) wall $(( $(date +%s) - S ))s" >> /tmp/p4t09/gate-b.meta
```

## 3a: reactor summary (gate-a-full.log)
```
[INFO] Reactor Summary for Java SDK A2A Parent 1.5.2.Final-SNAPSHOT:
[INFO] BUILD SUCCESS
[INFO] Total time:  26:14 min
[INFO] Finished at: 2026-12-03T17:02:12Z
(totals are from the surefire and failsafe XML, not from the log: see ../verification.md section 1 and gate-a-surefire-classes.tsv: 5,680 run, 0 failures, 0 errors, 121 skipped)
```

## 3b: multi-instance (gate-b-multi-instance.log)
```
[INFO] Tests run: 12, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 216.5 s -- in org.a2aproject.sdk.extras.queuemanager.replicated.tests.multiinstance.Phase3AuthorityMultiInstanceTest
[INFO] Tests run: 2, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 31.43 s -- in org.a2aproject.sdk.extras.queuemanager.replicated.tests.multiinstance.Phase4CrossNodeMultiInstanceTest
[INFO] Tests run: 14, Failures: 0, Errors: 0, Skipped: 0
[INFO] BUILD SUCCESS
[INFO] Total time:  04:10 min
```

## STEP 2: PushNotificationSenderTest loops
### s2-isolation-repeat20.log
```
[ERROR] Tests run: 20, Failures: 14, Errors: 0, Skipped: 0
[INFO] BUILD SUCCESS
```
### s2-unfixed-repeat200-load.log
```
[ERROR] Tests run: 200, Failures: 157, Errors: 0, Skipped: 0
[INFO] BUILD SUCCESS
```
### s2-fixed-repeat20.log
```
[INFO] Tests run: 20, Failures: 0, Errors: 0, Skipped: 0
[INFO] BUILD SUCCESS
```
### s2-fixed-repeat200-load.log
```
[INFO] Tests run: 200, Failures: 0, Errors: 0, Skipped: 0
[INFO] BUILD SUCCESS
```
### whole server-common module under load (5 runs)
```
run 1: 92s [INFO] Tests run: 1264, Failures: 0, Errors: 0, Skipped: 0
run 2: 88s [INFO] Tests run: 1264, Failures: 0, Errors: 0, Skipped: 0
run 3: 87s [INFO] Tests run: 1264, Failures: 0, Errors: 0, Skipped: 0
run 4: 88s [INFO] Tests run: 1264, Failures: 0, Errors: 0, Skipped: 0
run 5: 86s [INFO] Tests run: 1264, Failures: 0, Errors: 0, Skipped: 0
DONE
```

## STEP 1: RED (mutation) and GREEN runs
### s1a-green.log
```
[INFO] Tests run: 3, Failures: 0, Errors: 0, Skipped: 0
[INFO] BUILD SUCCESS
```
### s1ac-mutation-nothreadcontext.log
```
[ERROR] Tests run: 1, Failures: 1, Errors: 0, Skipped: 0
[ERROR] Tests run: 3, Failures: 1, Errors: 2, Skipped: 0
[INFO] BUILD SUCCESS
```
### s1b-green.log
```
[INFO] Tests run: 85, Failures: 0, Errors: 0, Skipped: 0
[INFO] BUILD SUCCESS
```
### s1b-mutation-no-disarm.log
```
[ERROR] Tests run: 85, Failures: 1, Errors: 0, Skipped: 0
[INFO] BUILD SUCCESS
```
### s1c-green.log
```
[INFO] Tests run: 1, Failures: 0, Errors: 0, Skipped: 0
[INFO] Tests run: 3, Failures: 0, Errors: 0, Skipped: 0
[INFO] BUILD SUCCESS
```
### s1d-run1.log
```
[INFO] Tests run: 1, Failures: 0, Errors: 0, Skipped: 0
[INFO] Tests run: 1, Failures: 0, Errors: 0, Skipped: 0
[INFO] BUILD SUCCESS
```
### s1d-mutation-nocapacity.log
```
[ERROR] Tests run: 1, Failures: 1, Errors: 0, Skipped: 0
[ERROR] Tests run: 1, Failures: 1, Errors: 0, Skipped: 0
[INFO] BUILD SUCCESS
```
### s1-regression.log
```
[INFO] Tests run: 22, Failures: 0, Errors: 0, Skipped: 0
[INFO] Tests run: 25, Failures: 0, Errors: 0, Skipped: 0
[INFO] BUILD SUCCESS
```

## Notes

- The focused STEP 1 and STEP 2 runs show `BUILD SUCCESS` next to failing tests. The command lines were not stored in the logs;
  the failing counts are the test results and the build status must not be read as a pass for those runs. The gate runs
  (3a and 3b) used the commands in the meta block above, with no failure-ignore option, and ended with exit code 0.
- Unfixed `PushNotificationSenderTest`: 14 of 20 failed in isolation, and 157 of 200 under load. Fixed: 0 of 20, 0 of 200,
  and 0 failures in 5 runs of the whole `server-common` module (1,264 tests each) under load.

## Post-review loop: gRPC waiting-path and capacity tests (8 runs)

Command (per run, offline, sandbox only; log `/tmp/p4t09/s5-grpc-auth-<n>.log`):
`mvn -B -ntp -o -pl tests/multiversion/grpc -Dtest='Phase4GRPCAuthenticatedLongPollTest,Phase4GRPCLongPollCapacityTest' -Dsurefire.failIfNoSpecifiedTests=false test`

```
run 1: 26s exit=0 [INFO] Tests run: 4, Failures: 0, Errors: 0, Skipped: 0
run 2: 24s exit=0 [INFO] Tests run: 4, Failures: 0, Errors: 0, Skipped: 0
run 3: 23s exit=0 [INFO] Tests run: 4, Failures: 0, Errors: 0, Skipped: 0
run 4: 24s exit=0 [INFO] Tests run: 4, Failures: 0, Errors: 0, Skipped: 0
run 5: 25s exit=0 [INFO] Tests run: 4, Failures: 0, Errors: 0, Skipped: 0
run 6: 24s exit=0 [INFO] Tests run: 4, Failures: 0, Errors: 0, Skipped: 0
run 7: 24s exit=0 [INFO] Tests run: 4, Failures: 0, Errors: 0, Skipped: 0
run 8: 24s exit=0 [INFO] Tests run: 4, Failures: 0, Errors: 0, Skipped: 0
DONE
```
Runs 1 and 2 were started from a shell that ended before run 3 (the loop died); runs 3 to 8 were restarted. All 8 passed (4 tests each). The exit field in the summary is not reliable; the test counts are.

## Post-review JSON-RPC guard change (review F3, developer decision)

Test first: `JSONRPCHandlerTest.selected03PolicyCurrentGenerationAndCreateConfigDeliveryVersionAreRejectedBeforeCustomHandler`.

```
s6-jsonrpc-guard-red.log   (guard at V1_0)  : Tests run: 2, Failures: 1 (the 0.3 call reached the custom handler: InternalError instead of UnsupportedOperationError)
s6-jsonrpc-guard-green.log (guard != V1_1)  : transport/jsonrpc  Tests run: 88, Failures: 0, Errors: 0, Skipped: 1
s6-jsonrpc-wire.log + .meta: transport/jsonrpc 88, reference/jsonrpc 254, tests/multiversion/jsonrpc 186, 0 failures, exit 0, wall 234s
```

The full reactor build and the multi-instance suite were **not** re-run after this change.

## Copies of the raw logs

The raw logs listed above are copied to `logs/` in this folder (the `.orig` and `.fixed` source backups are not copied). The SHA-256 of the
post-review logs:

```
096f920206aa46ee2e1b1651b395b5f4e4449b10ed1018695b9de6a5863bde3a  s5-grpc-auth-1.log
8274d4bbc935567117703bfb479f9fa57a348a037355a24fc321d663fa168bcc  s5-grpc-auth-2.log
70ecb924d68ddcab0ef72aad591d5c7214a0f9526f4fa697378db40741f4c06c  s5-grpc-auth-3.log
292dc6be833f6db250a6a32c18618845bb7bcd58ac2651ca6d92cb16cdc4a5aa  s5-grpc-auth-4.log
d752c1a6f70248f4b2372fb35a27eb6d69a2ad0de6eb6745f7086a0217ff55d4  s5-grpc-auth-5.log
9996b55b59a31250816a782fc4fc8e08c07e65af406e943df29e78d997fb7f3e  s5-grpc-auth-6.log
6c4b26190ed28611587bdcd7617e6f4a94d4bdca18a626626da3297353e90e5a  s5-grpc-auth-7.log
98f3e468bb7f1bd73888d8ee169cf538f74ed15183fcacfd0a3152017d8538ad  s5-grpc-auth-8.log
cac70dc1b87afa3cf48a04570fa5c1f64c86e719de1abe301dd9f13458e67212  s6-jsonrpc-guard-green.log
7f68bf8a36e421f8d92ec81ecaa390f16c4ceba39af3215e3b4d3f205e3b8f6a  s6-jsonrpc-guard-red.log
a8aad775de6e892c871ec33592e0b862c8fad3632a2964ac92c81a2040928726  s6-jsonrpc-wire.log
```

## After the JSON-RPC guard change: dependent modules (adjudication Q7)

Command (offline, one reactor so the changed `transport/jsonrpc` source is used; `verify` so the OpenTelemetry failsafe ITs run):
`mvn -B -ntp -o -pl transport/jsonrpc,reference/jsonrpc,extras/push-notification-config-store-database-jpa,extras/task-store-database-jpa,extras/multitenancy/tests/jsonrpc,extras/opentelemetry/integration-tests verify`
Log `logs/s7-dependents.log`, exit 0 wall 157s, BUILD SUCCESS, SHA-256 96166ddc3e58879b23294d12612df7191741228e05ad1e8a5a6c697eba378b2d.

```
transport/jsonrpc                                   88 run, 0 failures, 1 skipped (the existing @Disabled in JSONRPCHandlerTest)
reference/jsonrpc                                  254 run, 0 failures, 0 skipped
push-notification-config-store-database-jpa         47 run, 0 failures, 1 skipped (the existing @Disabled token-auth test)
task-store-database-jpa                            111 run, 0 failures, 0 skipped
opentelemetry/integration-tests                     13 surefire + 9 failsafe (OpenTelemetryA2AIT), 0 failures, 0 skipped
multitenancy/tests/jsonrpc                          15 run, 0 failures, 0 skipped
```

Not re-run after the change: `extras/queue-manager-replicated/tests-single-instance` (Kafka) and the multi-instance suite (14). Both were
judged not to reach the changed branch (the harness client sends `A2A-Version: 1.1`); that is a reading of the code, not a run.
