# Personal GCP reference infrastructure

These are **undeployed templates**, not a production-ready payment platform. Nothing here selects credentials, reads an existing account profile, creates a remote repository, or runs a cloud CLI. Review costs and security before any manual apply.

## Modules

| Module | Resources |
| --- | --- |
| `network` | Dedicated VPC, /24 subnet, Private Google Access, private services peering, Cloud NAT |
| `cloudsql` | Private-IP PostgreSQL 17, regional availability, backups/PITR, six databases, six distinct generated users/password secrets |
| `messaging` | Private single-node Kafka 3.9.1 KRaft VM, retained persistent disk, three-partition topic; private Redis 7.2 with AUTH |
| `cloudrun` | Per-service identity, pinned Secret Manager version references, direct VPC egress, startup/liveness probes |

All seven backends use **internal-only ingress**. Only the frontend is public. The frontend's nginx proxy calls the private gateway; the browser must use same-origin `/api`, not call a private Cloud Run URL directly. Every Cloud Run service routes **ALL_TRAFFIC** through the same VPC, including calls to `run.app` destinations. This matters: private-range-only egress does not send public-looking `run.app` addresses through the VPC and can fail internal ingress checks. Private Google Access/NAT are configured; verify this routing and ingress behavior in your chosen project before accepting any deployment.

Cloud Run's invoker IAM policy deliberately permits `allUsers` while ingress protects backend reachability. The current services do not mint Cloud Run identity tokens. Application JWT and the internal API key remain required. Do not mistake this for workload-to-workload IAM authentication; organizational restrictions on public IAM grants may reject this template. All runtime services have `min_instance_count=1` and `cpu_idle=false` so Kafka consumers, saga recovery, outbox and reconciliation scheduling continue between HTTP requests. This incurs continuous cost.

## Prepare manually in your personal project

1. Use only an explicitly selected **personal** project and personal credentials. No existing employer profile is assumed or reused. Obtain Application Default Credentials yourself outside this repository after checking the active identity.
2. Build/publish the eight images into a registry you control. Prefer image digests; configure image-pull permission for the Cloud Run service agent if needed.
3. Create three secrets yourself: base64 encoding of at least 32 random bytes for `JWT_SECRET`, at least 32 random characters for `INTERNAL_API_KEY`, and a 12–72 UTF-8-byte administrator password. Never put values in `.tfvars`, source, or shell history.
4. Copy `terraform.tfvars.example` to gitignored `terraform.tfvars`; supply your project, images and **secret names plus numeric versions**, not values. Adjust region and zone together.
5. With Terraform installed, run from this directory:

```powershell
terraform init
terraform fmt -check -recursive
terraform validate
terraform plan -out=payflow.tfplan
# Only after manually reviewing the plan, identity, project, costs and ingress:
terraform apply payflow.tfplan
```

Offline schema validation can use `terraform init -backend=false` followed by `terraform validate`; initialization still downloads provider packages. No deployment workflow automatically runs these commands.

## State and security limitations

- **Terraform state and saved plans contain generated database passwords and the Redis AUTH string.** `sensitive` output markings do not encrypt state. Use a private encrypted remote backend with restrictive IAM, locking and versioning before a real apply. Never commit state, plans, `.terraform`, or private variable files. This template intentionally does not pick a remote backend on your behalf.
- Supplied secret values are never read by Terraform; Cloud Run receives Secret Manager references. Database and Redis secrets are generated/managed by Terraform and therefore exist in state.
- Distinct database users improve rotation and attribution but Cloud SQL-created users are not a complete SQL authorization boundary. PostgreSQL default CONNECT/schema privileges and Cloud SQL user roles require a reviewed, manual least-privilege grant/revoke policy before production. Flyway currently runs as the runtime database user.
- Kafka is a **single node**, replication factor one, plaintext within a private VPC: **NON-HA**, no broker authentication/TLS, no quorum fault tolerance. A persistent disk is not a backup. Add multi-zone brokers/controllers, TLS/SASL, ACLs, backup/recovery and operational monitoring before real use.
- Redis is BASIC (non-HA), private AUTH with transit TLS disabled because the current gateway configuration does not enable Redis TLS. PostgreSQL uses private JDBC without an enforced TLS policy. Private networking is not equivalent to encryption/authentication.
- Default egress permits internet access through NAT. Tighten egress, image provenance, workload identities, application trust and secret rotation for a real environment.
- Kafka startup is asynchronous. Terraform creating a VM does not prove Kafka/topic readiness; notification service startup can fail if initialization is slow. Inspect the VM serial startup log and Kafka health before retrying service rollout.
- Cloud Run scales to at most three instances **per revision** here. The six database-backed services default to five connections per instance (`DB_POOL_SIZE`), so one active revision at each cap can consume **6 × 3 × 5 = 90** pooled connections. A two-revision rollout can approach **180**, before migrations, administration, maintenance and other clients. Check the selected Cloud SQL instance's actual connection limit and reserve headroom; lower pool/instance limits if necessary. Minimum idle is one per pool, acquisition timeout five seconds; account/transfer/ledger statement and lock timeouts are five/three seconds. Three Kafka partitions bound active consumers in the notification group. These are configuration budgets, not measured capacity claims.

## Lifecycle and cost

Cloud SQL, eight always-on Cloud Run services, Kafka VM/disk, NAT and Redis all cost money while idle. Configure budgets yourself. SQL and Cloud Run deletion protection are on by default, the Kafka VM is deletion-protected, and the Kafka data disk has `prevent_destroy=true`. Redis has no equivalent deletion guard in this template: review destruction plans carefully. Destroying a demo requires an explicit review, disabling the protections in configuration, and separately deciding whether to retain/delete the Kafka disk and database backups. Do not use `terraform destroy` as a casual reset.
