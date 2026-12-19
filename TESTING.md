# CamXly test protocol (from the blueprint, section 8)

Compare CamXly RAW+ Compute against the phone's stock camera, same phone, same framing, same light. Keep the original files.
CamXly writes one row per RAW+ shot to `Android/data/com.camxly.app/files/camxly_capture_log.csv`
(time, file, lens, camera id, RAW size, frames shot/merged, shutter, ISO, night, hdr, ultra_hdr, colour, denoise, sharpen, noise S/O, thermal state, process ms).
The last 10 shots also show in the app under Lens report.

## Scenes (shoot each on 0.5x, 1x, 2x, plus Macro where it fits)
| # | Scene | Look for |
|---|-------|----------|
| 1 | Daylight: foliage, building edges, printed text | detail at 100% crop, halos, false texture |
| 2 | Window interior/exterior, bright sky | HDR+ on vs off: clipped highlights, shadow lift, halos |
| 3 | Backlit face, bright night sign | highlight recovery, skin tone |
| 4 | Dim room, static chart | Night+ on vs off: noise, sharpness; shutter/ISO in the log |
| 5 | Dim room, moving subject | ghosting (merged frames count in the log) |
| 6 | Mixed LED lighting, grey card | white balance drift, colour noise |
| 7 | Repeat 10 shots in a row | process ms trend and thermal column (should stay below severe) |

## Settings matrix for one scene
Denoise off / soft / std / max, Detail soft / std / crisp, HDR+ on/off, Night+ on/off, Wide colour on/off, Ultra HDR on/off.
Change one at a time and keep the log row as the record.

## Pass criteria
- No crash, no half-written files, no leaked camera (switch lenses 20 times, background and resume).
- Std denoise beats Off on shadows/colour noise without waxy textures at 100%.
- HDR+ shows more highlight detail than HDR+ off, no visible ghost edges on moving people or leaves.
- Night+ shots are not blurrier than the 1/100 s ones in the log pairs.
- Thermal column never reaches severe in the 10-shot run; if it does, note the ambient temperature.
- P3 file looks the same colour as sRGB file in Google Photos (the ICC profile is applied), not oversaturated.
- Ultra HDR file shows brighter highlights in Google Photos on the Edge 70 panel.
