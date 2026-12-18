# Car test checklist: OBD2 features

The OBD2 adapter has not been tested with this app in a car yet, so treat every result as new.

**Safety**
- The driver only drives. A second person holds this list and does every check.
- Change settings and plug or unplug the adapter only while parked.
- Covering the lens and hard braking: only on a closed, empty area (private ground or a large empty car park), never on a public road. If there is none, skip them.
- Never drive closer to another vehicle, or brake hard in traffic, to make a feature react.

## 1. Parked, ignition on

| Check | Result |
|---|---|
| Settings: all six switches under "Car data features · Experimental" are off | |
| Classic Bluetooth adapter: pair it in the phone's Bluetooth settings (PIN is often 1234 or 0000). A Bluetooth LE one is found without pairing | |
| Settings: "Connect Bluetooth adapter" ends in "Connected" and shows `0 km/h (OBD)` | |
| Board connected, drive started: the chip reads "AI TRUSTED 100" | |
| Turn on "Car health" and wait about 70 s. The line under the switches shows outside temperature, battery and fault codes ("none" if there are none), or "no reading" if the car does not send one | °C: ____ V: ____ codes: ____ |
| Turn on "Throttle reminder", then let the engine idle for 10 s at a standstill without touching the pedal: it learns the idle position only while it is on and connected | |

## 2. Driving, one switch at a time

| Feature | Check | Result |
|---|---|---|
| Speed | The HUD shows `km/h · OBD` and agrees with the speedometer within a few km/h | |
| Camera check | Normal driving for 5 minutes: never "CAMERA COVERED" or "CAMERA PICTURE FROZEN" | |
| Camera check | Closed, empty area, 12 to 15 km/h: the second person, belt on, covers the lens without blocking the driver's view. After about 1.5 s the app says "CAMERA COVERED", shortly after that the board turns red | seconds: ____ |
| Camera check | Lens free again: the message goes after about 0.5 s and the board recovers | |
| Camera check | No message showing, car standing still, lens covered: nothing happens | |
| Following gap | From 30 km/h behind a vehicle at a normal distance: "Gap ~2.1 s" or similar. Below 30: nothing | |
| Hard braking | Closed, empty, dry area, nobody behind, belts on, drive started in the app: one firm stop from about 40 km/h saves one clip | |
| Hard braking | Normal braking and speed bumps save nothing | |
| Windscreen fog | Only with the board connected and if the car reports the outside temperature: no message in a dry cabin | |
| Car health | No message in a healthy car, also while starting the engine | |
| Throttle reminder | Only watch: if a collision warning comes up by itself, note whether "FOOT OFF THE THROTTLE" was right. It reads the throttle valve, so a diesel car may get it wrong | |

## 3. Parked again

| Check | Result |
|---|---|
| Unplug the adapter: speed falls back to GPS or a dash, no old values stay on screen | |
| All six switches off again: the HUD looks as it did before | |
| Wrong, missed or late messages (time, speed, place) | |
| Car, adapter and phone model | |
