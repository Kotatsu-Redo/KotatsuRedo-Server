# Privacy notice

**Kotatsu-Redo community server** · last updated 12 November 2026

This describes the **official instance** at `community.kotatsuredo.app`, operated by the Kotatsu-Redo
project and hosted in France. The server is open source, so other people run their own instances
with their own operators — see [Self-hosters](#self-hosters) at the end.

This notice covers only the community server: comments, ratings, suggestions and source telemetry.
With the community features off, the app contacts it only for two anonymous lookups that carry no
account — source health scores, and
[suggestions](#suggestions-with-the-community-features-off). Reading manga — the chapters and pages
themselves — never involves this server at all.

---

## The short version

- **There is no account in the usual sense.** No email address, no password, no phone number, no
  name. Your identity is a random key generated on your device.
- **We never store your IP address.** Not in a web-server log, not in the database, not anywhere. The
  reverse proxy has access logging disabled — permanently, and that is the whole mechanism.
- **You can erase everything from the app, instantly**, with no email confirmation and nobody to ask.
- **Nothing here is sold, shared, or used for advertising.** There is no advertising, no analytics
  product, and no third-party tracking of any kind.

---

## What the server holds

### Your identity

When you turn the community features on, the app generates **32 random bytes** on your device. That
key is your account. The server stores only its SHA-256 hash, the way a hashed API key is stored, so
a copy of the database contains no credential that could be used to log in as you.

Your public id is derived from that hash and looks like `eJrEznC1pMoflAzF5Mk1EU`. It identifies your
comments to other readers and means nothing outside this server.

If you set a **nickname**, it is stored as you typed it and shown with a four-character suffix
(`reader#ejre`) so two people can pick the same name.

If you donated and it was linked to your account, a moderator can mark you as a **supporter**, which
shows a crown next to your name on your comments. Nothing connects a donation to an account by itself,
because an account is only a key, so this is set by hand. The server stores only that yes or no, and
no payment details. Granting or removing it is recorded in the moderation log.

**If you lose the key, it is gone.** Nobody can recover it, because nobody — including us — has it.
That is the same property that stops anyone tying your comments back to you. Back it up: the app can
export it, and it travels in Android's automatic backup if you have that switched on.

### Two device fingerprints, taken once

When your identity is first created, and **only** then, the app sends two values:

| Value | What it is | What it is for |
|---|---|---|
| `ANDROID_ID` | An identifier Android gives to each app install on each device | Enforcing a device ban |
| MediaDrm ID | A DRM identifier many Android devices have | Flagging suspected ban evasion |

Both are **hashed with a secret held only by the server** before being stored, so the stored values
cannot be matched against a guessed device id by anyone who obtains the database.

Only the `ANDROID_ID` hash is ever acted on automatically. The MediaDrm hash is never enough to block
anybody: those identifiers are shared between devices of the same model, so a match only raises a
flag for a person to look at. Banning on one would ban a stranger who did nothing.

These are sent at signup and never again. Ordinary requests do not carry them.

### Getting your account back

Your key is the only proof that an account is yours. The server never treats an `ANDROID_ID` or
MediaDrm value as a login credential and never attaches a new key to an existing account because a
device identifier matches. If Android backup restores the original key, the account continues to
work. If that key is lost, the server cannot recover the account; a new key creates a new account.

### What you write

- **Comments**: the text, the work and chapter, the language detected from the text, when it was
  posted and last edited, and its like and dislike counts.
- **Ratings**: a number from 1 to 10 (half-stars) against a work.
- **Votes**: which comments you liked or disliked.
- **The days you were active** — dates only, no times — used to work out how long you have been
  around, which sets your posting rate limits.

### The manga you open

The same manga has a different address on every source, so to show its ratings and comments the app
asks the server which work an entry is. It does that when you open a manga's page, and — for
suggestions — for a few of the titles you read or favourited most recently. It sends what the source
shows: the entry's address on that source, its titles, year, type, genres, authors, and the address of its
cover image.

The server keeps a note of each entry your account asked about: the source, the entry's address on
it, the work it matched, the title it was matched on, the genres and authors the source listed, and the cover
address. These notes are how it learns that two sources carry the same work. Nothing is trusted on one
account's word: an entry is only relied on, a genre or author only published, a source only listed as carrying a
work, and a cover address only passed on once several accounts have reported the same thing. The notes
themselves are never shown to anyone.

A cover address that several accounts agree on is sent to other readers, so their app can show the
cover without first asking the site for the whole entry. Their app then fetches the image straight from
the site that hosts it, as it does when browsing that source. That request never passes through this
server, and the site sees it as it sees any other visitor, including their IP address.

They are, plainly, a record of which manga you opened while the community features were on. They
are in your export, and they are deleted with your account.

From these notes the server also counts, for pairs of works, how many accounts opened both — that is
what lets a suggestion say that people who read one manga often read another. Works an account rated
poorly (two stars or below) are left out of its contribution, and pairs it rated highly together
(four stars or above) carry more weight. A pair is kept only when at least ten accounts opened both,
and only the aggregate count and score are kept: it records no account. It is rebuilt from scratch
every day, so an account deleted today has left it by tomorrow.

### The manga you pass on

When a suggestion is not for you and you tell the app so ("not interested"), the app keeps that on
your phone, as it always did. With the community features on, it also sends it: which work it was,
that you passed on it, and when. The server keeps one note for each work you passed on, under your
account. It does not take that as having opened or read the work: passing on a manga neither adds it
to the notes of what you opened nor makes the server learn the manga if it did not already know it.

It is used only in aggregate, in two ways. First, a work you passed on is left out of what your own
account adds to the counts of works opened together; since a pair is kept only while at least ten
accounts share it, that can by itself decide whether a pair is still counted. Second, a work is ranked
lower in suggestions because of passes only once at least ten accounts, none of them brand new, have
passed on it, and then only a little. Nobody is ever shown that you, or anyone, passed on something.
Taking it back in the app removes the note, and deleting your account removes all of them. They are in
your export.

### Suggestions, with the community features off

Suggestions are on by default, whether or not you use the community features. With those off, the
app still asks the server for works like a manga you read, favourited or opened — that is also what
fills the "related" row on a manga's page. To ask, it sends only that manga's source and its address
on that source. The request carries no account, no key and no identifier of any kind.

The server keeps nothing about it. Nothing is written to the database, and the only log line is the
endpoint's own address and whether it answered — never which manga, and never your IP address. It
answers only for manga that several accounts have already established, so an answer describes the
work and never anybody's reading. For anything it does not know, the app builds suggestions on your
phone, as it always has.

### Rejected comments

When the word filter stops a comment, the server records which rule matched, the language, and
**the text you were trying to post**.

That text is kept for **30 days** and then erased. The rest of the record — which rule, which
language, and whether you reported it as a mistake — is kept, because those counts are how bad rules
get found and switched off. Without them, a broken word list quietly ruins the feature for a whole
language and nobody ever finds out.

### Moderation records

Every action a moderator takes is written to an append-only log: who did it, what they did, the
reason, and when. If a comment is removed, the log keeps a copy of its text — that is what makes the
log able to answer "what did it actually say" months later, and what makes a moderator's decision
reviewable rather than final.

**This log is not erased when you delete your account.** If you were moderated, your public id and
the reason remain in it. A record that its subject can delete is not an audit trail, and being able
to show what was done and why is a condition of operating a service like this responsibly.

### Source telemetry — optional, and separate

This is switched on separately from the rest, and off unless you say otherwise.

The app measures how well each manga *source* is working — did the request succeed, how long it
took, was it blocked — and uploads counts. **It never contains which manga you looked at**, or any
title, or any search you typed. It is about the source, not about you.

Each upload is tagged with a pseudonym that is **recomputed every day** as
`HMAC(your key, today's date)`. The server never stores your key, so once a request is over nobody
can work out which pseudonym belonged to which account — not us, not somebody holding the database
and every key the server has. It is deliberately built so that even we cannot undo it.

The raw rows are **deleted after 7 days**. What survives is a score per source per region, and each
day's totals per source — how many requests succeeded, failed or were blocked, and how many
pseudonyms reported them — with no pseudonym in them. Neither is about any person.

Your **region** is worked out on your device from your language and time zone — never from your IP
address — and is deliberately coarse: `EU`, `NA`, `APAC` and a handful more.

---

## What the server does not hold

- Your IP address.
- Your email address, phone number, or real name.
- What you search for, which chapters you read, or what is in your library. It does learn which
  manga you open while the community features are on — see [The manga you open](#the-manga-you-open).
- Any advertising or analytics identifier.
- Any third-party tracker. The server loads nothing from anyone else's domain.

The server never stores, proxies, or serves manga content of any kind. It holds discussion about
works and what it needs to recognise them, and nothing else.

---

## Who can see what

- **Your comments, nickname and public id**, and your supporter crown if you have one, are visible
  to anyone using the app.
- **Your ratings** are visible only as part of a work's average. Nobody sees what you personally gave
  a work.
- **Your votes** are never shown to anyone, including the person you voted on.
- **Which manga you opened** is never shown to anyone. Only what several accounts agree on is used.
- **Which manga you passed on** is never shown to anyone. It lowers a work in suggestions only once
  at least ten accounts that are not brand new agree, and it removes that work from what your own
  account adds to the counts of works opened together.
- **Moderators** can see everything above plus the moderation queues and the block log. They cannot
  see your key, your device hashes in any usable form, or your IP address, because the server does
  not have them.

---

## How long things are kept

| | |
|---|---|
| Comments | Until you delete them, or you delete your account |
| Ratings and votes | Until you change them, or you delete your account |
| Rejected comment text | 30 days |
| Rejected comment counts | Indefinitely — not linked to you after account deletion |
| Notes of the manga you opened | Until you delete your account |
| Manga you passed on | Until you take it back, or you delete your account |
| Counts of works opened together | Refreshed daily; contains no account |
| Suggestion lookups without an account | Not kept at all |
| Raw telemetry | 7 days |
| Telemetry scores and daily totals | Indefinitely — aggregate, not about any person |
| Moderation log | Indefinitely |
| Your identity | Until you delete it |
| Database backups | 7 days |

### About backups

The database is backed up daily and each backup is kept for **seven days**, then destroyed.

This is the one place where "deleted immediately" needs a qualification, and it is better said than
discovered: when you delete a comment or your whole account, it goes from the live database at once
and stops being visible to anyone straight away — but it survives in backups until those age out. So
the honest promise is **gone immediately, and gone everywhere within seven days**.

Backups are only ever restored to recover from a failure of the whole service, never to look
something up.

---

## Deleting everything

**Settings → Community → Delete my data**, in the app. It happens immediately. There is no email
loop and nobody to ask, because your key is the only proof required.

What happens:

- Your ratings are **erased**, and every affected work's average is recalculated on the spot.
- Your votes are **erased**.
- Your notes of the manga you opened, and the cover addresses in them, are **erased**. What they
  helped establish — that two sources carry the same work, or what genre it is — describes the manga
  rather than you, and stays.
- Your notes of the manga you passed on are **erased**.
- Your comments are **blanked**. The empty rows stay so that replies other people wrote underneath
  them still have a thread to hang from — they carry no text, no nickname and no id. Nothing of yours
  remains in them.
- Your identity row, nickname, every key that spoke for it, and your device hashes are
  **deleted** - so a later install on the same phone starts over rather than finding you again.
- Moderation log entries about you, if any, remain — see above.

Uninstalling the app does not do this. Uninstalling leaves your comments up; the button removes them.

---

## Your rights

The server is operated from France, so the GDPR applies.

Two of them are buttons in the app rather than requests to us, which is deliberate:

- **Erasure** — *Settings → Community → Delete my data*. Immediate, no confirmation loop.
- **Access and portability** — *Settings → Community → Export my data*. Downloads everything the
  server holds about your account as a JSON file: your comments (including any a moderator removed),
  your ratings, your votes, the notes of the manga you opened including the genres, authors and cover addresses
  in them, the manga you passed on, your nickname, whether you are marked as a supporter, and when the account was created.

For correction, restriction or objection, or to complain about how this is run, reach us through the
[Discord](https://discord.gg/eu3gnd89gP) or the
[issue tracker](https://github.com/Kotatsu-Redo/Kotatsu-Redo/issues).

Be aware of the limit built into the design: **we cannot identify you.** If you write to us asking
for your data, we have no way to tell which account is yours — there is no email address to match
against. Holding the key is the only proof of identity that exists here, which is exactly why access
and erasure are buttons authenticated by that key rather than a process run by us. That is the direct
cost of collecting nothing, and we think it is the right trade.

Two things cannot be exported even in principle, and the export file says so itself: your key (the
server only ever had its hash) and your telemetry (keyed by a pseudonym recomputed daily from that
key, so nobody can work out which rows were yours).

The legal basis for holding what is held is legitimate interest: running a discussion service, and
being able to moderate it. The telemetry is consent, given by switching it on and withdrawn by
switching it off.

You have the right to complain to a supervisory authority — in France, the
[CNIL](https://www.cnil.fr/).

---

## Children

The community features are for people aged **18 or over**. The app itself is not age-restricted, and
with the community features switched off it makes only the anonymous lookups described above, which
carry no account and leave nothing behind.

If we learn that an account belongs to someone under 18, it is removed.

---

## Changes

This notice is versioned in the repository alongside the code it describes, so its history is public
and any change is a visible commit. Material changes will be announced on the Discord.

---

## Self-hosters

If you run your own instance, you are the operator of it and this notice is not yours. Two things to
change before you publish your own version:

- **The operator and contact** — the Discord and issue tracker above are the official instance's.
- **The hosting location and the law that follows from it.** The GDPR section assumes an EU host and
  names the CNIL, which is the French authority. If you host in the US, DMCA safe harbour matters and
  you should register a designated agent instead.
- **The backup retention**, if yours differs from seven days.
- **Anything you put in front of the instance.** This notice describes traffic arriving directly at the server. A CDN or a tunnel in the path terminates TLS and logs addresses, and if you add one you have to say so.

Everything describing **what the software collects and for how long** is a property of the code and
is true for your instance too, provided you have not changed it and you have left access logging off
in `deploy/Caddyfile`. If you turn that on, the claim that IP addresses are never stored stops being
true for your instance, and you must say so.
