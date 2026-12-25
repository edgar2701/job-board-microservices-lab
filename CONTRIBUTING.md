# Contributing

Thank you for your interest in this lab. Keep changes small and focused, and open a pull request against `main`.

## Before you open a pull request

- Run `just check`: it runs every unit suite and linter. The [README](README.md#tests) lists the integration suites, which need Docker.
- Never commit credentials, tokens or `.env` files.

## Developer Certificate of Origin (DCO)

This project uses the [Developer Certificate of Origin 1.1](https://developercertificate.org/). By signing off a commit you certify that you wrote the change, or that you have the right to submit it under the [MIT license](LICENSE) of this project.

Every commit needs a `Signed-off-by` trailer with the name and email address of its author. Git adds it when you pass `-s`:

```sh
git commit -s -m "fix(users): explain the change"
```

You can use your GitHub no-reply address (`ID+USERNAME@users.noreply.github.com`, shown in *Settings → Emails*). Set it for this repository with `git config user.email`.

### Fixing a missing sign-off

- Last commit only: `git commit --amend -s --no-edit`
- Several commits: `git rebase --signoff origin/main`
