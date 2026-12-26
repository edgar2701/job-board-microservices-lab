# Security policy

This is an educational lab that runs on one machine. It is not a production service, and every port it publishes is bound to `127.0.0.1`.

## Supported versions

There are no releases. Only the current `main` branch receives fixes.

## Report a vulnerability

Use [private vulnerability reporting](https://github.com/edgar2701/job-board-microservices-lab/security/advisories/new) (the *Security* tab, then *Report a vulnerability*). Do not open a public issue or pull request for a security problem.

Include the affected service or file, the steps to reproduce the problem, and its impact. One person maintains this project, so answers are best effort, with no fixed response time.

## Scope

These are deliberate choices for a local lab, not vulnerabilities:

- The published seed accounts and their shared password. They exist only in the local database.
- Plain HTTP on the loopback interface.
- Read-only anonymous access to the local Grafana.

A way to reach the lab from another machine, to bypass authentication or roles, or to run code through the build or the workflows is in scope.
