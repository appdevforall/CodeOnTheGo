---
name: sqlite-schema-design
description: Design or revise a SQLite database schema in the house style - column layout, table and key naming, separate indexes, opaque ids, normalization, and trigger-based validation using the sqlite-js extension. Use whenever asked to design, write, review or change a database schema, tables, indexes or triggers.
---

# SQLite schema design

Portability is unimportant: target SQLite and use its features.

## Layout

* Show the schema to the reader, not just a summary of it.
* Within table definitions, left-align column names vertically.
* Left-align the rest of each column definition vertically.
* Pad with blanks, never tabs.
* Add comments where necessary, and left-align them vertically too.

## Table names

* Simple or compound nouns.
* Start with an upper case letter; capitalize each word (`ColorRole`).

## Keys and ids

* A primary key that is a simple autoincrement integer is named `id`.
* A foreign key to it is named as the foreign table with a lower case first letter and `Id` appended (`themeModeId` references `ThemeMode.id`).
* Ids are opaque, meaningless integers when possible.

## Indexes

* An index that could be declared inside the table definition or outside it goes outside, as `CREATE INDEX` or `CREATE UNIQUE INDEX`.
* This lets a database ship without indexes, to reduce its size, and have them recreated on reception.

## Normal form

* Prefer third normal form.
* Fourth normal form is acceptable with a stated justification.
* Other normal forms may be used if argued for.

## Validation

* Validate data with triggers on both insert and update.
* Use the sqlite-js extension for validation beyond what plain SQL can do. Other SQLite extensions are allowed if needed.

## File names stored in a database

* A file that sits beside its database is referenced by name only, with no path.
* Reject by trigger any name with `/`, `\`, or any other path trick. Prefer an allow list: letters, digits, underscore and dot.

## Single-row tables

* Enforce the single row.
* Make every column NOT NULL.

## Process

* Before the definition is solidified, ask the questions you have and list the decisions to be made now.
* When asked to justify a design choice, give a solid argument, or say that there is none.
