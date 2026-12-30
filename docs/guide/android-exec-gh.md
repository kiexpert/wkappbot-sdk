# `exec gh` with the saved sign-in

The token never enters the gh process. gh gets a placeholder and speaks plain HTTP to a socket file in the run's private
folder (`http_unix_socket`); the app adds the token outside it and answers only the gh process of that call.

Only `api.github.com` and `uploads.github.com` are served. With the sign-in these stop working:

- `release download`, `run download`, `attestation`, run and job logs: GitHub redirects them to another host.
- Anything gh starts `git` for (`repo clone`, `pr checkout`, git over https): gh has no other program on its `PATH`, and the placeholder opens nothing.
- `gh api` or `--hostname` to any other host.

A command classified as only reading signs `GET`, `HEAD` and a GraphQL query, nothing else.

Refused at the socket, whatever words the command used: `DELETE` calls, forced ref updates, and GraphQL mutations that
delete or move refs. Writes need the same owner approval as the `github_*` tools before the sign-in is given at all.

Checked on a Linux host with the shipped gh version (`scripts/gh-socket-proof.py`); not yet run on a phone.
