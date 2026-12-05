# AWS emulator

The lab runs an AWS API emulator as the `aws` compose profile. It serves SQS, SNS, DynamoDB and S3 over HTTPS on `127.0.0.1:9297`.

## Image

- Built from `Dockerfile.aws-emulator` as `training/aws-emulator:local`, on `public.ecr.aws/amazonlinux/amazonlinux:2023-minimal`.
- Source: the AWS Emulator user guide describes this build path (Dockerfile from the Linux RPM, Arm package on Apple silicon) and publishes no prebuilt image: [Getting started with Docker](https://docs.aws.amazon.com/emulator/latest/userguide/getting-started-docker.html). The version list is at `https://downloads.aws.com/aws-emulator/packages/aws-emulator/LTS/versions.json`, and the [versioning guide](https://docs.aws.amazon.com/emulator/latest/userguide/versioning.html) gives the pinned-file pattern `aws-emulator-<version>-1-aarch64.rpm`.
- The emulator is installed from the RPM at the `LTS/latest` URL. The version is not pinned: it is whatever that package is when the image is built. Read it in the container with `aws-emulator --version`, which prints the version, release date and commit. When tested, the versioned RPM names from the list returned HTTP 403, so the build uses the `latest` URL.
- Verifying the package: the RPM is signed by `SSM Publishing <ssm-publishing@amazon.com>`, key ID `2e5bf49bd940f624`. The [Linux guide](https://docs.aws.amazon.com/emulator/latest/userguide/getting-started-linux.html) publishes the key at `https://downloads.aws.com/keys/gpg/current.asc` with fingerprint `98BC F336 A3BE 53B7 34E9 67C5 2E5B F49B D940 F624`. The Dockerfile does not import the key, so `rpm -i` reports the signature as NOKEY. Check it outside the image before trusting a rebuild: import the key, download the RPM and its `.sig` file, and run `gpg --verify`. The Dockerfile pins the SHA256 of the verified RPM and fails the build if the `latest` package changes; updating it is a deliberate step (verify the new `.sig`, then replace the hash).
- The Dockerfile sets `HOME=/home/emulator`, runs as UID 1000, and sets `EMULATOR_BIND_ADDRESS=0.0.0.0` so the port is reachable from the compose network.

## Compose and recipes

From `compose.yaml`:

- `profiles: [aws]`, `mem_limit: 2g`.
- `command: ["-p","9297","--auth","off","-t","off"]`: port 9297, request authentication off, telemetry off.
- `ports: ["127.0.0.1:9297:9297"]`. Every published port of this stack binds `127.0.0.1`.

Recipes (`justfile`):

- `just aws-up`: builds the image, starts the service and copies the CA and Java truststore to `.state/aws-emulator/`.
- `just aws-ca`: copies the CA and truststore again. Run it after any emulator restart.
- `just aws-health`: calls the health endpoint with the copied CA and prints `ok`.
- `just health` checks the emulator too when the `aws` profile is selected.
- `just services-up` (containers) and `just aws-ca` (hybrid mode) both need the current CA.

## CLI

`aws-emulator --help` (summary):

| Option | Environment variable | Default | Meaning |
|---|---|---|---|
| `-b, --bind <ip>` | `EMULATOR_BIND_ADDRESS` | `127.0.0.1` | Address to bind |
| `-p, --port <port>` | `EMULATOR_DATA_PORT` | `9297` | Port to listen on; `0` picks a free port |
| `-t, --telemetry on\|off` | `EMULATOR_TELEMETRY` | `on` | Usage telemetry. `off` wins over the environment variable and the config file; `on` cannot override them |
| `-a, --auth on\|off` | none | `on` | Require SigV4 signatures with this run's keys |
| `--idle-timeout <seconds>` | none | none | Exit after that many seconds without an API call |
| `-v, --version` | none | none | Print version, release date and commit |

Admin route: `GET /__admin/health` returns 200 with body `ok` when the emulator works.

Startup logs warn that the emulator listens on `0.0.0.0` (expected in a container) and, with `-a off`, that it accepts any request, signed or not.

## Files and paths

Inside the container, with `HOME=/home/emulator`:

- `/home/emulator/.aws/emulator/<port>/ca.pem`: CA certificate (PEM). The directory is named after the port.
- `/home/emulator/.aws/emulator/<port>/truststore.p12`: Java truststore (PKCS12), one entry with alias `aws-emulator`.
- `/home/emulator/.aws/emulator/<port>/config`: generated AWS config, with `region = us-east-1`, `endpoint_url = https://127.0.0.1:<port>`, `ca_bundle` pointing at `ca.pem`, and `s3 = signature_version = s3v4`.
- `/home/emulator/.aws/emulator/telemetry/`: telemetry outbox and server-config cache.

On the host, after `just aws-up` or `just aws-ca`: `.state/aws-emulator/ca.pem` and `.state/aws-emulator/truststore.p12`.

The CA and truststore are regenerated on every start. Any copy taken before a restart is stale.

With `-a off` no credentials file is written. With `-a on` the keys are written to `<port>/emulator_credentials` in the home folder; the lab does not use that mode.

## TLS

- The certificate is self-signed (subject `CN=rcgen self signed cert`) and is the one the server presents.
- Subject Alternative Names: `DNS:localhost`, `IP:127.0.0.1`, `IP:::1`.
- The name `aws-emulator` is not in the SAN. A client on `training-net` that calls `https://aws-emulator:9297` fails hostname verification with this CA. Containers therefore either share the emulator's network namespace (`network_mode: "service:aws-emulator"`) or use hybrid mode.
- Java clients trust the CA through the truststore: `-Djavax.net.ssl.trustStore=<truststore.p12> -Djavax.net.ssl.trustStoreType=PKCS12`. The truststore has no password protection; `keytool` accepts any password.

## Ports

Only port 9297 was observed listening. The startup warning says the emulator also opens ports for resource endpoints that do not check request signatures. These were not observed in the checks behind these notes. Every published port must keep the `127.0.0.1:` prefix.

## Memory

Measured in the container: about 194 MiB idle, about 195 MiB at peak under a sustained SQS and DynamoDB load. The compose limit is 2 GiB.

## Services

Verified behaviour:

- **SQS**: create, send, receive. A `RedrivePolicy` is stored and applied: a message moves to the dead-letter queue after `maxReceiveCount` receives. `VisibilityTimeout` hides a received message until it expires.
- **SQS FIFO**: sends need `--message-group-id` and a deduplication ID; without a group ID the send fails with `MissingParameter`.
- **SNS to SQS**: fan-out works only when the subscribed queue has a policy that allows `sns.amazonaws.com` to perform `sqs:SendMessage` with `aws:SourceArn` set to the topic ARN. Without it the emulator withholds the notification. The message body is the SNS JSON envelope.
- **SNS HTTP subscriptions**: the subscription can be created. The emulator reports when the endpoint cannot be reached; delivery to a live HTTP listener is not verified.
- **DynamoDB**: `attribute_not_exists` conditional writes (`ConditionalCheckFailedException` on conflict), global secondary index queries, TTL, and Streams. Streams record only writes made after streaming is enabled.
- **S3**: put, get and list through `127.0.0.1` and `localhost`.
- **Queue URLs**: `https://127.0.0.1:9297/000000000000/<queue-name>`. A separate container cannot reach `127.0.0.1` of the emulator; a container sharing its network namespace can.

Restart: all queues, buckets and tables are gone after a restart, and the CA changes. Use `just aws-ca` afterwards.

## SDK requirements

- **boto3**: needs `AWS_DEFAULT_REGION`; `AWS_REGION` alone raises `NoRegionError`.
- **Go**: the stdlib TLS client and AWS SDK for Go v2 need `AWS_CA_BUNDLE` (or an equivalent pool); without the CA they fail with `certificate signed by unknown authority`.
- **Java**: the truststore properties above are required; without them the handshake fails with `PKIX path building failed`.
- **AWS CLI**: needs `AWS_CA_BUNDLE`, `AWS_ENDPOINT_URL=https://127.0.0.1:9297`, and `AWS_REGION` (or `AWS_DEFAULT_REGION`) to be set.

## Telemetry

The emulator's default is telemetry on, sending usage and error data to `aws-emulator-telemetry.us-west-2.api.aws`. The lab stack passes `-t off` in `compose.yaml`, so telemetry is off in this lab. `EMULATOR_TELEMETRY=off` or `[telemetry] enabled = false` in `/home/emulator/.aws/emulator/config.toml` also disable it.

## Known limitations

- Auth is off in the lab (`--auth off`): the emulator accepts unsigned requests from anything that can reach the port. The loopback publish is the only access control.
- Resource ports that bypass signature checks may appear; see Ports.
- SNS HTTP delivery to a live endpoint is not verified.
- Emulator state is not persisted across restarts.
