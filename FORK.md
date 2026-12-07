# The fork

How this fork (`datend3nker/OpenLink`) tests changes before they go to
[Hale-MTU/OpenLink](https://github.com/Hale-MTU/OpenLink). This file and the fork's workflow exist only here.
The forks of OpenWatch and OpenVitals take this library from here, and run the same way.

## Branches

- `review` is the fork's default branch: upstream's `main` with the branches under test merged
  in. Nothing is developed on it. `main` follows upstream's `main` and nothing else.
- A change is a branch from upstream's `main`, as for any upstream PR. It reaches `review`
  through a pull request into `review`, never straight.
- Upstream's `main` comes into `review` by a merge (`git merge upstream/main`), not a rebase.
- The apps' forks point their submodule at this fork, and their `submodule-pointers` check
  holds each pointer to a commit on this `review`: a change reaches an app's test release only
  after it is merged here.

## A change, start to end

1. Branch from `upstream/main`, push to the fork, open a PR into `review`, label it
   `needs-testing` (and `fork-only` if it never goes upstream). An upstream PR opened before
   testing stays a draft.
2. `verify` runs on the PR. Merge it when green.
3. In each app fork that uses the change: a `review-in/<branch>` PR into its `review` moves the
   submodule pointer to this `review`; merged, the app's fork release carries it.
4. Test the app's release, tick the checklist here: label `tested` instead of `needs-testing`.
5. Open the upstream PR from the same branch (or mark its draft ready), unless it is
   `fork-only`. An app change that needs it goes upstream after it.

What is under test: [`is:pr label:needs-testing`](https://github.com/datend3nker/OpenLink/pulls?q=is%3Apr+label%3Aneeds-testing).

Upstream's `wiki` workflow does not run on the fork; `verify` also runs on pushes to `review`.
