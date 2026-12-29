# Keeping a project's theme in Git

A project's theme is in the `cogo-theme` folder of the project. Git ignores it, because `cogo-theme/.gitignore` contains `*`.

## Include the theme

1. Delete `cogo-theme/.gitignore`.
2. Add and commit the folder:

```bash
git add cogo-theme
git commit -m "Add project theme"
```

From then on, changes to the theme show up in Git like other files.

## Stop including it

1. Create `cogo-theme/.gitignore` containing one line: `*`
2. Remove the folder from Git, keeping your files:

```bash
git rm -r --cached cogo-theme
git commit -m "Stop tracking project theme"
```

## Before you include it

* Anyone who gets the repository gets the theme's images and sounds. Check that you may share them.
* Earlier commits keep the theme even after you stop including it.
* Git stores a new copy of each changed file, so frequent changes make the repository grow.
* `theme.db` is a binary file: Git can't show or merge changes to it. If two people change the theme, pick one version.
