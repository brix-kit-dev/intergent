# NC-41 / NC-43 / NC-43-IR Network Camera User Guide

Minato Keisoku Co., Ltd. (株式会社みなと計測)

This guide covers installation, setup and operation of three network cameras. They share one web interface but differ in resolution, power class, storage limits and environmental rating, so check the model label under the camera base.

## Models at a glance

| Model | Resolution | Form | Night vision | Intended location |
|---|---|---|---|---|
| NC-41 | 4 MP (2560×1440) | Dome | None (color only, minimum 0.05 lux) | Indoor |
| NC-43 | 8 MP (3840×2160) | Bullet | None (color only, minimum 0.02 lux) | Outdoor |
| NC-43-IR | 8 MP (3840×2160) | Bullet | Infrared, up to 30 m | Outdoor |

## Safety

- Use only an IEEE 802.3af/at PoE source or a 12 V DC adapter that meets the ratings in the Specifications section.
- Do not install the NC-41 outdoors. It has no weather protection.
- Do not point any model directly at the sun. Sensor damage from sunlight is not covered by the warranty.
- Do not look into the infrared LEDs of the NC-43-IR from closer than 0.5 m.
- When mounting above 2 m, attach the supplied safety wire to a structural point.

## In the box

Camera, mounting template, 4 screw sets, safety wire, T20 wrench, quick sheet with serial number and setup code, and (outdoor models) a waterproof RJ45 gland. Cables, switch, microSD card and the DC adapter PA-12 are not included.

## Installation

### Cable lengths

| Connection | Cable | Maximum length | Notes |
|---|---|---|---|
| PoE (data and power) | Cat5e or better | 100 m | Measured from the switch port to the camera |
| PoE with extender NX-1 | Cat5e or better | 200 m total | One extender only; NC-41 and NC-43 only |
| DC 12 V power | AWG18 | 10 m | Longer runs cause a voltage drop and restarts |
| Audio input line | Shielded | 5 m | All models |
| Alarm input and output | 2-core, AWG22 | 50 m | NC-43 and NC-43-IR only |

The NC-43-IR cannot be powered through the NX-1 extender because the extender cannot pass Class 4 power.

### Mounting

1. Decide the camera position and check the field of view with a temporary connection before drilling.
2. Stick the mounting template on the surface and drill four holes of 6 mm diameter.
3. Insert the wall plugs. Do not use the supplied plugs in plasterboard; use a hollow-wall anchor.
4. Route the cable through the base or the side notch.
5. On outdoor models, assemble the waterproof gland around the RJ45 plug before connecting. Tighten the gland nut by hand until it stops, then no more than a quarter turn with pliers.
6. Fix the base with the screws and connect the safety wire.
7. Adjust the direction. The NC-41 dome rotates 355 degrees and tilts 0 to 75 degrees. The bullet models pan 360 degrees and tilt 0 to 90 degrees.
8. Tighten the T20 screws to lock the position.

For outdoor installation, make a drip loop in the cable below the camera so that water does not run into the connector.

### Inserting a microSD card

1. Disconnect power.
2. Open the card cover with the T20 wrench. On the NC-41 the slot is inside the dome; on the bullet models it is on the underside.
3. Insert the card with the contacts facing the circuit board until it clicks.
4. Close the cover with the rubber seal seated, or water resistance is lost.
5. After power-up, format the card under Settings > Storage > Format.

The NC-41 accepts cards up to 256 GB. The NC-43 and NC-43-IR accept cards up to 512 GB. Use Class 10 or U3 cards made for continuous recording. A U3 card is required for 8 MP recording at 8 Mbps or more.

## First setup

1. Connect the camera to a PoE switch port. Startup takes about 60 seconds (about 90 seconds on the NC-43-IR).
2. On a computer in the same network, run the Minato Camera Finder, or look up the address in your router.
3. By default the camera uses DHCP. If no DHCP server answers within 30 seconds, it uses 192.168.1.108.
4. Open https://<camera address> in a browser and accept the self-signed certificate.
5. Create the administrator password. It must have at least 10 characters and include letters and digits. There is no factory default password.
6. Set the time zone and NTP server. Recordings are stamped with this time.
7. Choose the recording mode and check the live view.

After five wrong passwords, the account is locked for 15 minutes. Restarting the camera does not shorten the lock.

## Status LED

The status LED is on the back of the NC-41 base and on the underside of the bullet models. "Slow" means once per second and "fast" means four times per second.

| LED pattern | Meaning | What to do |
|---|---|---|
| Off | No power, or LED disabled in settings | Check power and the LED setting |
| Solid red | Booting | Wait up to 90 seconds |
| Slow red blink | No network link | Check cable and switch port |
| Fast red blink | Hardware fault | Note the error code in the web interface, contact support |
| Solid green | Running, connected | Normal |
| Slow green blink | Waiting for first setup | Create the administrator password |
| Fast green blink | Firmware update in progress | Do not remove power |
| Alternating red and green, slow | Network reset in progress | Release the button |
| Alternating red and green, fast | Factory reset in progress | Release the button and wait |
| Solid orange | Recording stopped because of a microSD fault | Check the Storage page |
| Slow orange blink | Power is insufficient for the IR LEDs (NC-43-IR) | Use a PoE+ (802.3at) source |

The LED can be turned off under Settings > System > Indicator. The fast red blink is always shown, even when the LED is disabled.

## Power

### PoE classes

| Model | PoE class | Standard | Maximum draw at the camera | Minimum switch budget per port |
|---|---|---|---|---|
| NC-41 | Class 2 | IEEE 802.3af | 5.5 W | 7.0 W |
| NC-43 | Class 3 | IEEE 802.3af | 9.5 W | 15.4 W |
| NC-43-IR | Class 4 | IEEE 802.3at | 18.0 W | 30.0 W |

If the NC-43-IR is connected to an 802.3af port, it still boots and records, but the infrared LEDs stay off and the LED blinks orange.

When both PoE and DC 12 V are connected, the camera uses DC power and switches to PoE without restarting if DC fails. The NC-43-IR is an exception: it restarts once when it switches.

## Recording

### Recording modes

- Continuous: records all the time.
- Event: records from 5 seconds before an event until 20 seconds after it.
- Schedule: records during the hours you set, per weekday.
- Off: live view only.

Motion detection works on all models. Line crossing detection is available on NC-43 and NC-43-IR with firmware 3.2 or later.

When the card is full, the oldest files are deleted first. You can turn this off; recording then stops, and error C-203 is shown.

### Default video settings

| Model | Codec | Default frame rate | Default bitrate | Maximum frame rate |
|---|---|---|---|---|
| NC-41 | H.265 | 15 fps | 4 Mbps | 30 fps |
| NC-43 | H.265 | 15 fps | 8 Mbps | 25 fps |
| NC-43-IR | H.265 | 15 fps | 8 Mbps | 25 fps |

Switching to H.264 roughly halves the recording time for the same picture quality.

### Recording hours by card size

Approximate hours of continuous recording at the default settings, without audio.

| Card size | NC-41 (4 Mbps) | NC-43 / NC-43-IR (8 Mbps) |
|---|---|---|
| 32 GB | 16 h | 8 h |
| 64 GB | 33 h | 16 h |
| 128 GB | 66 h | 33 h |
| 256 GB | 132 h | 66 h |
| 512 GB | Not supported | 132 h |

Notes:

- Turning on audio reduces recording time by about 3 percent.
- About 5 percent of the card is reserved for the file system and event index. The figures above already allow for this.
- Scenes with constant movement, rain or snow, and infrared noise at night can shorten recording time by up to 30 percent.
- Replace cards used for continuous recording every 2 years (see C-204).

## Network ports

| Port | Protocol | Use | Can be changed | Default state |
|---|---|---|---|---|
| 80 | TCP | HTTP (redirects to HTTPS) | Yes | Enabled |
| 443 | TCP | HTTPS web interface | Yes | Enabled |
| 554 | TCP/UDP | RTSP streaming | Yes | Enabled |
| 8000 | TCP | Management API | Yes | Disabled |
| 123 | UDP | NTP (outgoing) | No | Enabled |
| 3702 | UDP | Device discovery | No | Enabled |
| 5004–5005 | UDP | RTP media | Yes | Enabled |
| 587 | TCP | Email notification (outgoing) | Yes | Disabled |

The main stream is at rtsp://<address>:554/main and the sub stream at rtsp://<address>:554/sub. Up to 4 simultaneous streams are supported on the NC-41 and up to 6 on the NC-43 models.

## Firmware update

Check the installed version under Settings > System > Information. Download firmware from https://support.example.jp/nc/. The NC-41 uses the file series NC41-x.x.bin. The NC-43 uses NC43-x.x.bin. The NC-43-IR uses NC43IR-x.x.bin. Loading the file of another model is rejected with error C-301.

1. Export the configuration under Settings > System > Backup.
2. Open Settings > System > Firmware.
3. Select the file and click Update.
4. Wait for the camera to restart. The update takes 3 to 5 minutes, and the LED blinks green fast.
5. Reload the browser page and check the version.

Important:

- Do not remove power during the update.
- To update from a version older than 2.0, first install 2.6, then the latest version. A direct update fails with error C-302.
- Downgrading below 3.0 is not possible once 3.0 or later is installed.
- Settings are kept through a normal update.

## Resetting the camera

There are two kinds of reset. Both use the RESET button, which is next to the microSD slot.

### Network reset

Use this when you cannot reach the camera because of wrong network settings.

1. With the camera powered and running, press and hold RESET for 5 seconds, until the LED alternates red and green slowly.
2. Release the button.

The network settings return to DHCP and the default ports. The administrator password, recording settings and recorded files are kept.

### Factory reset

Use this when you have forgotten the password or before you pass the camera to someone else.

1. Disconnect power.
2. Hold RESET and reconnect power.
3. Keep holding for 10 seconds after the LED turns solid red, until it alternates red and green fast.
4. Release the button and wait about 2 minutes.

All settings, including the password and certificates, are erased. Files on the microSD card are not erased; format the card separately if you give the camera away.

On a running camera, holding RESET for longer than 5 seconds still performs only a network reset. A factory reset is possible only when the button is held while power is connected.

## Error codes

Codes are shown on the System > Log page.

| Code | Meaning | Action |
|---|---|---|
| C-101 | Internal temperature too high | Improve ventilation; recording pauses until it cools |
| C-102 | Internal temperature too low | Heating starts on NC-43-IR; other models wait to warm up |
| C-110 | Supply voltage too low | Check cable length and power source |
| C-111 | Insufficient PoE class for infrared (NC-43-IR) | Use an 802.3at source |
| C-201 | No microSD card | Insert a card |
| C-202 | Card cannot be read | Format, or replace the card |
| C-203 | Card full and overwrite disabled | Enable overwrite or change the card |
| C-204 | Card near end of life | Replace the card |
| C-205 | Card too slow | Use a U3 card |
| C-301 | Firmware file for another model | Download the correct file |
| C-302 | Firmware version step not allowed | Install 2.6 first |
| C-303 | Firmware file damaged | Download the file again |
| C-401 | IP address conflict | Assign another address |
| C-402 | NTP server not reachable | Check UDP 123 and DNS |
| C-403 | Email could not be sent | Check server, port 587 and credentials |
| C-501 | Image sensor fault | Contact support |
| C-502 | Infrared LED fault (NC-43-IR) | Contact support |
| C-503 | Clock battery low | Set NTP; contact support to replace the battery |

## Specifications

| Item | NC-41 | NC-43 | NC-43-IR |
|---|---|---|---|
| Image sensor | 1/2.7 inch | 1/2.5 inch | 1/2.5 inch |
| Lens | 2.8 mm fixed | 4 mm fixed | 4 mm fixed |
| Horizontal field of view | 105° | 88° | 88° |
| Operating temperature | -10 to 40 °C | -30 to 50 °C | -30 to 50 °C |
| Storage temperature | -30 to 60 °C | -40 to 60 °C | -40 to 60 °C |
| Operating humidity | 20 to 80 %RH | 10 to 95 %RH | 10 to 95 %RH |
| Ingress protection | IP20 | IP66 | IP67 |
| Audio | Built-in microphone | Line input | Line input and microphone |
| Alarm I/O | None | 1 in / 1 out | 1 in / 1 out |
| DC input | 12 V, 0.6 A | 12 V, 1.0 A | 12 V, 2.0 A |
| Weight | 380 g | 720 g | 810 g |
| Dimensions | ø110 × 82 mm | 72 × 70 × 180 mm | 72 × 70 × 195 mm |

## Maintenance

Clean the front window every 3 months with a soft, damp cloth, or monthly near the sea or busy roads. Check the gland and card cover seals once a year.

## Frequently asked questions

**Why does my NC-43 image turn very dark at night?**
The NC-43 has no infrared LEDs. Add external lighting or use the NC-43-IR.

**My NC-43-IR shows a picture but no infrared at night.**
Check that the port supplies 802.3at power. An 802.3af port is not enough.

**Does a factory reset delete my recordings?**
No. Recordings stay on the microSD card until you format it.

**The camera restarts at night when infrared turns on.**
With DC power, check that the adapter is rated at 2.0 A or more and the cable is no longer than 10 m.

## Warranty

- The cameras carry a 3-year limited warranty from the date of purchase.
- The NX-1 extender and PA-12 adapter carry a 1-year warranty.
- microSD cards, safety wire and gland seals are consumables and are not covered.
- Damage from lightning, water entering through a badly fitted gland or cover, direct sunlight on the sensor, or modification is not covered.
- Proof of purchase and the serial number are required for a claim.
- Data stored on the card or in the camera is not covered. Back it up before sending the camera for repair.

Support: 0120-000-641 (weekdays 10:00 to 17:00 Japan time), https://support.example.jp/nc/
