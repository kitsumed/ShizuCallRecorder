---
title: About Misleading and Non-Compliant Forks
description: Learn about the security risks of unreviewed, vibe-coded ShizuCallRecorder forks running with ADB shell privileges, stolen attribution, and how to identify non-compliant projects.
---
# Misleading and Non-Compliant Forks
## ShizuCallRecorder Quick Story

As ShizuCallRecorder is becoming more popular, all sorts of people have started engaging with the project. In our early days, users would sometimes make a quick fork for personal use, make a couple of edits, maybe with AI agents, and use it for themselves. Now that we have passed **2.2K+ stars on GitHub**, we are facing a new kind of fork. They are often non-compliant, misleading in some way, and in general are acting outside of the FOSS/GPL spirit, actively trying to promote themselves.

For a more detailed story on how and why the project was created, see the [introduction](./introduction.md).

## Common Non-Compliant and Risky Behaviors

Over the following 4 months, and ever since then, I have found several forks and projects that violate our GPL license. Their actions go from attribution stealing, to being bad-faith actors, and having behavior that goes against the FOSS/GPL spirit even when not strictly a license violation. What all of these forks have in common is their heavy usage of AI agents. Some of these forks can be classified as vibe-coded (meaning there is little to no human interaction), while others are AI-assisted to varying degrees.

In my observations, these forks typically come from unknown or small developer accounts with little to no visible activity or projects on GitHub, and they do the following:

* **Poor Security Practices:** They generate features with AI without proper code review, skip basic security practices, do not attest or make immutable releases, and in some cases release unoptimized binaries (big APK sizes due to R8 disabled).
* **Blind Reliance on AI:** Some developers push code they do not appear to understand. We know this because they sometimes commit their AI-generated "planning" markdown files that contain false assumptions treated as fact in the LLM conclusions. Because ShizuCallRecorder needs ADB to run code as the `shell` user, it runs with **elevated permissions close to a root user**. This means that unreviewed code like those from vibe-coded forks carry **a bigger risk of compromising your device**.
* **License Violations & Misrepresentation:** Some forks also do the following:
  * **Stripping our GPL license** and **not crediting us** (despite explicit notice in our files that humans (and indirectly LLMs) need to keep / add attribution).
  * Playing with their words to **claim they built the app entirely from scratch** while asking for donations.
  * **Relicensing the entire repository under a different license.**

> [!NOTE]
> GPL-3.0 explicitly permits forks and commercial use, and using AI as a tool during development is not an issue. The main problem is compliance, forks must remain under the GPL, retain original copyright and attribution notices (including in the app About/Licenses section), document major changes, and follow our additional terms under Section 7 (such as not reusing our unique application ID or impersonating the project). You can read the [full license here](https://github.com/kitsumed/ShizuCallRecorder/blob/main/LICENSE).

## Examples of Misleading or Non-Compliant Projects

Below are examples of forks that **violated our license and/or did misleading actions**.

> [!IMPORTANT]
> **Please do not harass or spam any developers mentioned below.** This page exists to show a list of examples of forks that were non-compliant or did misleading things. This page main goal is to inform users about them and the potential risks of using similar projects. 


### CallVault
Fork that previously stripped parts of our copyright, claimed full authorship in donation prompts, and used multiple accounts for self-promotion on XDA. They only restored all of the copyright notices and updated their prompts after being confronted about the license violation.

<details>
<summary>Show more details</summary>

- **Details:**
  - While the README credited ShizuCallRecorder, the maintainer removed our copyright notices from all source files and scrubbed our name from the in-app disclaimer.
  - In-app donation prompts previously stated that the fork author built the entire application alone.
  - Two accounts (the main maintainer account and `sindo11`) were used to promote the fork on XDA. `sindo11` was created later, made only two posts total, and its only reaction came from the main maintainer account. After we reported the activity, XDA moderators deleted the promotional posts and banned `sindo11`.
- **Proof:**
  - <a href="https://web.archive.org/web/20261128000847/https://github.com/madkongo/CallVault/issues/66" target="_blank" rel="nofollow noopener noreferrer">Archived issue about license violation and misleading donation prompts</a>
  - <a href="https://web.archive.org/web/20261128002115/https://github.com/timschneeb/awesome-shizuku/issues/193" target="_blank" rel="nofollow noopener noreferrer">Archived Awesome-Shizuku unlisting request (with XDA screenshots)</a>

</details>

### AVault
Call recording application containing **~86–90% of ShizuCallRecorder source code** and the same folder tree architecture, with all original attribution stripped and the project relicensed under MIT.

<details>
<summary>Show more details</summary>

- **Details:**
  - Scanning with `jscpd` showed ~86 to 90% exact match with ShizuCallRecorder source code. All original copyright headers, license files, and attribution were removed.
  - After we filed a DMCA takedown notice with GitHub, the brand-new repository saw rapid star and fork spikes. The values were jumping to 150 forks before dropping back to 26, and fluctuating between ~500 and ~1,000 stars in a single week. We documented and reported these behaviors to GitHub in the same ticket.
  - While waiting for GitHub to process our request, the maintainer pushed a commit adding a minimal text mention of the GPL, while still omitting our copyright notices and attempting to license new code under MIT. This violates the GPL-3.0 requirement that derivative works remain licensed as a whole under the GPL.
- **Proof:**
  - <a href="https://web.archive.org/web/20261128005446/https://github.com/arpanjot-coding/AVault/tree/aceef7bddd8e6189a6650c273ef928e758d344bb" rel="nofollow noopener noreferrer" target="_blank">Archived GitHub Repo</a>
  - <a href="https://github.com/github/dmca/blob/master/2026/12/2026-12-23-shizucallrecorder.md" target="_blank" rel="nofollow noopener noreferrer">GitHub DMCA follow-up takedown notice</a> (the original repository and author account were deleted during the initial takedown, preventing GitHub from acting)

</details>