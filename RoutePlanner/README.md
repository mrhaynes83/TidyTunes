# TidyRoutes (Android)

Plan a multi-stop driving route and have the app put the stops in the most
efficient order, then drive it with Google Maps.

## Features

- Add stops by typing an address, tapping **Paste**, or long-pressing the map.
  Supports up to 300 stops.
- **Paste** takes any text (an email, a route sheet, rows copied from a
  spreadsheet) and pulls out just the addresses, ignoring names, phone
  numbers, order numbers, prices, and notes. Addresses split over several
  lines are joined back up. You get a ticked list to review before they're
  added. Works best with US and Canadian addresses; PO boxes are skipped.
- Addresses with no town ("18 Boston Post Rd") are looked up near the other
  stops you're adding, or near you.
- **Optimize route** reorders stops for the shortest trip. Toggles above the
  list choose how:
  - **Start & end at home**: the route leaves from and returns to a saved
    home or warehouse address (long-press the toggle to change it).
  - **Farthest stop first**: drive straight to the stop farthest from the
    start, then work your way back, finishing near home.
  - **From my location** / **Return to start**: start where you are now, and
    optionally come back (used when home is off).
- Numbered markers and the route line on a Google Map.
- **Navigate** opens Google Maps turn-by-turn. Google Maps allows 10 stops per
  trip, so longer routes are split into parts (stops 1–10, 11–20, …).
- **Full-screen views**: the map and list buttons at the top show the map or
  the stop list on its own. Tap the same button again, or press Back, to
  return to the split screen.
- **Export** (share button at the top): send the route as text (numbered
  stops plus Google Maps links), share or save it as a CSV spreadsheet, or
  copy it to the clipboard.
- Check off stops as you finish them; re-optimize the rest any time.
- Drag stops to reorder by hand, swipe or tap the bin to delete.
- Your stops are saved between sessions.

## How optimization works

The app first plans the order on the phone (nearest-neighbour, then 2-opt and
Or-opt improvements) using straight-line distances. When road routing is on,
it then asks the Google Routes API to re-order the stops by real driving
(up to 25 stops at a time), keeping your start, end and farthest-first rules.

## Road miles

With road routing on, the summary shows road miles and drive time for the
stops still to do, and the map line follows the roads. The app never shows
as-the-crow-flies miles: without road routing (or offline) it says road miles
are unavailable, and the map line is dashed.

To turn it on (uses the same API key as the map):

1. Google Cloud Console → APIs & Services → Library → **Routes API** → Enable.
2. APIs & Services → Credentials → edit your key → add **Routes API** to its
   allowed APIs.
3. Reopen TidyRoutes.

Cost: the app asks only when the route changes, reuses answers, skips live
traffic, and stops at 2,000 calls a month, well under Google's free monthly
allowance for the Routes API. At the cap, road miles pause until next month.

## Getting the APK

Every push that touches `RoutePlanner/` runs the **TidyRoutes APK** GitHub
Actions workflow, which runs the tests, builds `TidyRoutes.apk`, and attaches
it to a new GitHub release. Open the latest release on your phone, download the
APK, and allow installing from your browser when Android asks.

## Showing the map (Google Maps API key)

Without a key the app still plans routes and navigates in the Google Maps app,
but the in-app map is hidden. To turn it on:

1. In the Google Cloud Console, create a project, enable **Maps SDK for
   Android**, and create an API key (restrict it to Android apps with package
   `com.mrhaynes.routeplanner` if you like).
2. In this GitHub repo: Settings → Secrets and variables → Actions → New
   repository secret, name `MAPS_API_KEY`, value = the key.
3. Re-run the workflow (Actions → TidyRoutes APK → Run workflow) and install
   the new APK.

For local builds, put `MAPS_API_KEY=your-key` in `RoutePlanner/local.properties`
and run `./gradlew assembleDebug`.
