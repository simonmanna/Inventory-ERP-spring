# QuickBooks proof reader

Step 0 of the QuickBooks Desktop migration tool. It checks one company file and answers:

1. Does QuickBooks give every posting line with a transaction ID, payroll included?
2. Do those lines add up to the QuickBooks trial balance at every month-end?
3. Can the file be read month by month, and how long does it take?

It only reads. It changes nothing in QuickBooks, installs nothing and does not use the internet.

## Before you start

- A Windows PC with QuickBooks Desktop that opens the company file.
- The QuickBooks **Admin** login, and nobody else in the file (single-user mode).
- Try it first with a sample company: *File > Open Previous Company* or *Open a sample file* on the start screen.
- Tell the owner of a real file what you do, and work on a copy or after a backup.

## Run it

1. Copy the folder `proof` to the PC, for example to `C:\qbd-proof`.
2. Open the company file in QuickBooks as Admin. Close all windows inside QuickBooks.
3. Double-click `start.cmd`.
4. QuickBooks asks whether the program may have access. It warns that the program has no certificate; that is expected.
   Choose **Yes, whenever this QuickBooks company file is open**. Leave the box about personal data (social security
   and card numbers) **empty**.
5. Wait. The window shows the month it is reading.
6. Send back the file `summary.txt` from the new folder `result-...`.

`summary.txt` holds counts and timings only, no names and no amounts. The folder `private` holds client data: keep it on
the PC, and delete it when the result has been discussed.

When it is done you can take the access away again: *Edit > Preferences > Integrated Applications > Company Preferences*.

## Options

Open a command window in the folder and add them after `start.cmd`:

| Option | Meaning |
|---|---|
| `-Compare Year` | Compare each year-end instead of each month-end. Faster for large files |
| `-To 2028-12-31` | Last day to read; without it, today. Sample companies hold dates in the future |
| `-From 2020-01-01` | First day to read. Question 2 is then only checked if nothing lies before it |
| `-CompanyFile "C:\...\file.qbw"` | Open this file instead of the one that is open |

## If something goes wrong

| Message | What to do |
|---|---|
| Not installed on this PC | QuickBooks Desktop is missing, or it is QuickBooks Online |
| A window is open inside QuickBooks | Close every window and message in QuickBooks, start again |
| QuickBooks did not allow access | Log in as Admin, single-user mode, start again and allow the access |
| Question 2 says NO | Send `summary.txt`. `private\differences.csv` names the accounts and stays on the PC |
| Anything else | Send the text of `private\error.txt` after checking that it holds no client names |

## For developers

- `pwsh -NoProfile -File test.ps1` runs the tests against an invented company, also on Linux.
- The script has to run on Windows PowerShell 5.1: ASCII only, no newer syntax.
- `Send-Query` is the only way to QuickBooks and refuses everything that is not a query.
- Not proven by the tests: how a real QuickBooks fills the Journal report. That is what this step finds out.
