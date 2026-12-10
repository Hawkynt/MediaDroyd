# Third-party notices — `:core:library`

## Converted code

| Source | Licence | Used for |
| --- | --- | --- |
| [FFmpeg](https://ffmpeg.org) `libavformat/mov.c` (`mov_read_chpl`, `mov_read_chap`, `mov_read_chapters`) — © the FFmpeg developers | LGPL-2.1-or-later | `Mp4Chapters` — Nero `chpl` and QuickTime chapter-track reading, converted |
| [libudfread](https://code.videolan.org/videolan/libudfread) `src/ecma167.c`, `src/udf_volume.c`, `src/udfread.c` — © VLC authors and VideoLAN (Petri Hintukainen) | LGPL-2.1-or-later | `disc.Udf` — UDF volume, partition (metadata partition included), file set, file entry and file identifier reading, converted |
| [libbluray](https://code.videolan.org/videolan/libbluray) `src/libbluray/bdnav/mpls_parse.c`, `clpi_parse.c`, `navigation.c` — © the libbluray authors (Petri Hintukainen, John Stebbins et al.) | LGPL-2.1-or-later | `disc.BluRay` — playlist, stream number table, chapter mark and entry point map reading and the play items' cut, converted |

Box layouts follow ISO/IEC 14496-12; Ogg pages follow RFC 3533 and comment headers the Vorbis I specification;
Ogg chapters follow the Xiph "Chapter Extension" to Vorbis comments. ISO 9660 images follow ECMA-119 and the Joliet
specification. The DVD-Video information files (`disc.DvdVideo`) follow the DVD-Video structure as documented on the
DVD-Video information pages (dvd.sourceforge.net, "mpucoder"); libdvdread (GPL) was used only as the oracle, through
FFmpeg's `dvdvideo` demuxer.

## Test fixtures

`src/test/resources/chapters` was written by FFmpeg (PyAV 19.0.2, libavformat 63) with
`src/test/make-chapter-fixtures.py`; the expected chapters in `ChaptersTest` are what FFmpeg reads back from them.

`src/test/resources/disc` was written by `src/test/make-disc-fixtures.sh`: the DVD by dvdauthor 0.7.2+ and spumux, the
Blu-ray by tsMuxer (git c6b1186), the images by cdrtools' mkisofs. The expected titles, chapters and streams in
`DiscTitlesTest` are what FFmpeg's `dvdvideo` demuxer (libdvdread, libdvdnav) and `bluray:` protocol (libbluray) read
from the same discs; the image listings in `DiscImageTest` are 7-Zip's and `isoinfo`'s.
