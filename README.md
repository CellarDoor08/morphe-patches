# Temporary Test Builds

This branch holds temporary `.mpp` test builds (plus a remote source manifest and icon) for testing in Morphe Manager. It is separate from `main`, `dev`, and feature branches, and can be deleted anytime.

- **Remote source URL (shows the AMOLED profile icon + updates):** https://raw.githubusercontent.com/CellarDoor08/morphe-patches/test-builds/patches-bundle.json
- **Direct file:** `AKR-morph-patch.mpp` (bundle name `AKR morph patch`, unsigned, 23744344 bytes, SHA-256 `c32f8bb77aa22506ae5c7515ea7c1ed7526aa1a385b735e6e8061d0d8b037a0e`)
- **Icon:** `patches-bundle.png` (512×512 PNG, 154679 bytes)
- **Built from `main` at `588056ea5`** (based on `v2.6.0`, tree identical to PR #18 `445b553b6`):
  - PR #1: Navigation bar orientation setting
  - PR #2: Rounded corners option for Full width feed media
  - PR #3: Card style option (Default, Match theme, Glass), pure black feed gap, and 24dp max spacing for Rounded post cards
  - PR #4: Override hidden height caps, actual-card-width sizing, and Fit without cropping for Feed media max height
  - PR #5: Ambient light card style (Glow area, Intensity, Spread, Speed) for Rounded post cards
  - PR #6: Ambient light refinements (rounded glow corners, Glow color, Lit cards, and light-gray fallback)
  - PR #7: One card feed (Minimal single-post layout with uncropped aspect-ratio sizing, tight glow, glass rim, bare buttons, and Prev/Next dock) and bundle rename to `AKR morph patch`
  - PR #8: One card feed improvements (auto-hide bottom nav bar on Next/scroll down, zero-overlap glow spacing, top comment card on text/link posts, Like + count + Save only in feed, Glow spread & speed sliders, and AMOLED profile icon)
  - PR #9: One card feed link-post & comment improvements (rounded glowing card and top comments for all link posts, fix flair-only glow on subreddits like r/soccer, and dynamic 0/1/2 spacious top comments)
  - PR #10: One card feed comments & height fixes (keep Like/Save outside the glowing card, unwrap QSF-tracked sections, skip 0px section gaps, fix subreddit page height and peeking next-post avatar with bottom dock mask, refresh/realign on rotation, and harden top-comment fetching/fallback)
  - PR #11: One card feed Book-spread split (side-by-side layout with faint center spine on wide horizontal screens, automatic fallback to stacked when narrow or for very wide media, live `Book-spread split` toggle) and space-aware 0/1/2 top comments on photo and video posts
  - PR #12: Fix squished tall images, give left-side media more width and height in Book-spread split, remove lit-up corner glow wedges, and keep the native 1/N counter and pagination dots visible on multi-photo galleries
  - PR #13: Reclaim collapsed Home top bar space, slightly slim the bottom dock, fit Book-spread split width to each media post's aspect ratio (centering narrow portrait media), and show more title, caption, text-post, and top-comment lines when space exists (still max 2 comments)
  - PR #14: Scale comment cards up on unfolded screens, keep stacked vertical/portrait posts grouped cohesively without large empty voids, give title-only posts wider right-pane comments, and expand Book-spread split support for ultra-tall and 16:9 media
  - PR #15: Fix 2-line caption cutoff bug (up to 6 lines in split, 4 stacked, 8–14 on text posts) and add vertical-fill split guard
  - PR #16: Restore 100% stock font size on titles, captions, and comments; keep web links, text posts, square, and landscape photos full-width stacked; split only portrait photos (<= 4:5) with a wide 410dp+ right reading column
  - PR #17: Upgrade Book-spread split to 3 modes (Off, Auto, Always) and pick strictly from 5 fixed split ratios (25/75, 40/60, 50/50, 60/40, 75/25) to maximize space and keep text lines readable
  - PR #18: Always use a balanced 50/50 split in Book-spread mode whenever a post has no real photo/video media (text, title-only, web link cards, and link preview thumbnails), and keep link thumbnails stacked in Auto mode
