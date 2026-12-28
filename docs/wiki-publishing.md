# Editing the wiki without wiki access

The wiki is a separate git repository that some tools (such as cloud agents)
cannot push to. Two GitHub Actions jobs bridge that. Neither touches `main`.

- **Wiki sync** (branch `wiki-sync`) copies the wiki into `docs/wiki/` and
  records the wiki commit it copied in `docs/wiki-source`.
- **Wiki publish** (branch `wiki-publish`) pushes `docs/wiki/` back to the wiki.

## Publish an edit

1. Refresh the copy: on `wiki-sync`, write anything new into
   `.github/wiki-refresh` (a date will do), commit and push. Wait for the
   "Wiki sync" run, then fetch.
2. Start from that copy. On `wiki-publish` (create it from `wiki-sync` if it
   does not exist; otherwise check it out as is, no force push):

       git rm -rq docs/wiki
       git checkout origin/wiki-sync -- docs/wiki docs/wiki-source

3. Edit the pages in `docs/wiki/`, commit (without `[skip ci]`) and push.
4. Check the "Wiki publish" run, then refresh the copy again (step 1) and read
   the pages back.

## What the publish job refuses

- A wiki that moved on since the copy was taken (someone edited it on the web).
  Refresh the copy and redo the edits.
- Deleted or renamed pages, and symbolic links. Do those on the wiki itself.
- Pushes by anyone but the repository owner. Cloud agents push as the owner.

The repository and its wiki are public: keep secrets, legal analysis and
details of how to exploit unfixed bugs out of both.
