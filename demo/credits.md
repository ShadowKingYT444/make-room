# Make Room sample footage

The three source videos are listed on Wikimedia Commons under [Creative Commons Attribution 3.0](https://creativecommons.org/licenses/by/3.0/). The sample clips are adapted excerpts. Please retain these credits when sharing them. The beach and Swiss Alps listings indicate that independent review of the original uploads is pending.

| Sample | Source and creator | Changes |
| --- | --- | --- |
| Aqua Coast, Coast - Opening, Coast - Ending | [Aerial view of sand beach. Top view sea waves. Drone footage](https://commons.wikimedia.org/wiki/File:Aerial_view_of_sand_beach._Top_view_sea_waves._Drone_footage.webm) by Nature video, HD - 4K · [Original publication](https://www.youtube.com/watch?v=-U5_GOl4Uhc) | First 12 seconds, increased saturation and synthetic surf audio. The two shorter versions are re-encoded cuts with a deliberate sound gap in the ending. |
| Swiss Ascent | [Top of europe: Flight over majestic Swiss mountains](https://commons.wikimedia.org/wiki/File:Aerial_views_of_the_Swiss_Alps.webm) by anotherview · [Original publication](https://www.youtube.com/watch?v=NmBsO-JrZpE) | Seconds 4–12. Color and contrast adjusted. Silent. |
| Waterfall Dive | [Diving Vøringsfossen waterfall with iFlight Bumblebee V2 and a GoPro7 naked.](https://commons.wikimedia.org/wiki/File:Diving_V%C3%B8ringsfossen_waterfall_by_drone.webm) by Marius Arnesen · [Original publication](https://www.youtube.com/watch?v=JMaGvJ3WEI8) | Seconds 5–11. Color and contrast adjusted. Silent. |

All five files use 960 × 540 H.264 video at 24 frames per second. The three coast clips use AAC audio. FFmpeg generated a surf-like test signal from filtered, modulated pink noise.

## Last Copy demonstration

Select **Aqua Coast** for exclusion while retaining both shorter cuts. Opening covers seconds 0–5 of Aqua Coast. Ending covers seconds 7–12 with the sound muted from roughly second 2 to 4 of that cut. Together they leave the picture and sound at 5–7 seconds uncovered, plus the sound at 9–11 seconds. Small boundary differences can occur because the encoder works in audio blocks.

Retaining Aqua Coast instead covers the original footage of both short cuts. Swiss Ascent and Waterfall Dive are unrelated controls.

To rebuild the examples from the three original WebM files, see [the sample generator](../tools/sample.py). The app runs from the included MP4 files without contacting the source sites.
