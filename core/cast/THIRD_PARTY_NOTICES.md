# RootEncoder

The MPEG-TS framing in `CastTransportStream` is adapted from [RootEncoder's MPEG-TS packetizer, PES, PSI, and AAC framing](https://github.com/pedroSG94/RootEncoder/tree/5dcb864caf813e91d18462f6e4bb9a514a250b30/srt/src/main/java/com/pedro/srt/mpeg2ts), Copyright (C) 2024 pedroSG94. Licensed under the [Apache License 2.0](https://github.com/pedroSG94/RootEncoder/blob/5dcb864caf813e91d18462f6e4bb9a514a250b30/LICENSE.txt). The license is also bundled in `META-INF/LICENSE-RootEncoder.txt`.

The adaptation uses one program, independent audio and video continuity counters, and the encoder timeline for its program clock. It wraps each segment with the program tables for HTTP Live Streaming.
