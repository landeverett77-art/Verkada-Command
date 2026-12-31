# Verkada Radar Sweep

Android field-survey application for authorized discovery and inspection of Verkada camera assets.

## Scope
- Animated circular radar with range rings, sweep beam, and nearby BLE observations.
- Authorized, user-specified IPv4 subnet inventory checks.
- Field notes and CSV audit export.
- Receive-only BLE observation.

Door access, mobile credentials, unlock, and alarm-disarm features are not part of this application.

## Important limitations
- BLE RSSI provides rough proximity only. Marker angles are stable visual placement, not measured direction or compass bearing.
- Network endpoint reachability and certificate text are evidence, not proof of device identity.
- Only scan networks and assets for which you have explicit authorization.
- API keys and organization credentials must remain server-side.

The Android project is being standardized around Gradle and Jetpack Compose.
