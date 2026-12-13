# Aqua Advanced V0.3 experimental build

Independent app ID dev.dreame.control.aquaadvanced. Starts a bounded Android foreground service from the visible Robot page; continues on screen lock, Home, navigation, and normal task removal if Android allows it. Notification permission and enabled channel required. Notification and UI stop further rounds, not the physical current wash. No automatic restart on process death or force stop. Live telemetry guards remain mandatory, and self-wash completion code 68 follows upstream filtering. Up to five rounds, 45 minutes overall, supervised operation. Not yet validated on a real Aqua10 after backgrounding. Debug signed; signature can differ between runners.

## V0.4
Adds supervised repeated auto-empty (1–3 cycles), verified active-to-idle transition, minimum 120 seconds between commands, 15 minute task timeout, no retry on unknown or blocked telemetry, shared mutual exclusion and notification stop. Cooldown is a conservative experimental choice, not a manufacturer-certified duty cycle. No continuous fan override. Real Aqua10 auto-empty telemetry and background behavior remain unverified.
