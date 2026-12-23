# ButoPilot v1.7.1

## Added
- Refresh Browser button on the automation monitor screen, below Rotate Proxy / Rotate Device. Tapping it reloads the active tab, for example when a page shows "Webpage not available".

- Select Country proxy mode beside Top Tier Country Only, with a country dropdown (52 countries). Only proxies from the chosen country are selected, including on rotation; if none are in the pool, fresh proxies for that country are fetched first. Saved per profile.


- Rotate IP on Block toggle: if the site answers 403/429/503 on the main frame, rotate to the next healthy proxy and reload (60-second cooldown).
- Root Deep Clean toggle: clears cookies, cache, history and web storage before the run starts.

## Browser
- Browser identities updated to current stable Chrome/Edge 159 (was Chrome 124 from 2024), which sites were flagging as an outdated browser.
- WebView settings aligned with modern Chrome defaults: Safe Browsing on, single-window navigation so new-window links load in the same tab, standard text zoom.
- Renderer crash recovery: if the browser renderer is killed (common with many tabs), the dead tab is dropped and can be recreated instead of staying blank.
- Note: the browser engine itself is Android System WebView, updated through the Play Store; keep it updated for the latest engine.

## Removed
- Traffic Generator section and its bottom navigation tab. Home, Auto, VPN and Profile tabs are unchanged; existing app data is kept as-is.

## Assets
| Asset | Description |
|---|---|
| ButoPilot-v1.7.1-Release.apk | Release build |
| ButoPilot-v1.7.1-Debug.apk | Debug build |
