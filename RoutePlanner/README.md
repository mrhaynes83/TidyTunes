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
- **Shop names**: when pasted text has a name before the address (like
  "1. Dollar General 651 Windham Rd"), the list shows just the name (the
  address only for stops with no name). Tap a stop and choose "Edit name" to
  add or change a name.
- **Undo** brings back deleted stops (single deletes, swipes, "Remove
  completed" and "Remove all"), from the button on the message that appears
  or the undo arrow at the top.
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
- Numbered markers and the route line on an OpenStreetMap map.
- **Navigate** opens Google Maps turn-by-turn. Google Maps allows 10 stops per
  trip, so longer routes are split into parts (stops 1–10, 11–20, …).
- **Full-screen views**: the map and list buttons at the top show the map or
  the stop list on its own. Tap the same button again, or press Back, to
  return to the split screen.
- **Export** (share button at the top): send the route as text (numbered
  stops plus Google Maps links), share or save it as a CSV spreadsheet, or
  copy it to the clipboard.
- **Pin a stop**: tap it and choose "Pin as stop #N". Pinned stops (purple,
  with a pin icon) keep their number when you optimize; the other stops are
  arranged around them. Tap again to unpin.
- Check off stops as you finish them; re-optimize the rest any time.
- Drag stops to reorder by hand, swipe or tap the bin to delete.
- Your stops are saved between sessions.

## How optimization works

The app asks OSRM, a free OpenStreetMap routing service, for the road
distance between every pair of stops (one request), then works out the order
on the phone (nearest-neighbour, then 2-opt, Or-opt and swap improvements
with random restarts), keeping your start, end, farthest-first rule and any
pinned stops. If the service can't be reached it uses straight-line
distances for the order and says so.

## Road miles

The summary shows road miles and drive time for the stops still to do, and
the map line follows the roads. These come from OSRM's free public servers
(no account, key or card). The app never shows as-the-crow-flies miles: if
the service can't be reached it says road miles are unavailable and the map
line is dashed.

The free servers ask for light use, so the app only asks when the route
changes, reuses answers, waits a second between requests and stops at 300
requests a day.

## Getting the APK

Every push that touches `RoutePlanner/` runs the **TidyRoutes APK** GitHub
Actions workflow, which runs the tests, builds `TidyRoutes.apk`, and attaches
it to a new GitHub release. Open the latest release on your phone, download the
APK, and allow installing from your browser when Android asks.

## Map

The in-app map is OpenStreetMap (via osmdroid). It needs no API key, account
or billing. Map data © OpenStreetMap contributors.

For local builds, run `./gradlew assembleDebug` in `RoutePlanner/`.
