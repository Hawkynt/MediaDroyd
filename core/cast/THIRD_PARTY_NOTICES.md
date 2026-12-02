# mp4parser

`CastFragmentMuxer` uses [mp4parser 1.9.56](https://github.com/sannies/mp4parser/tree/mp4parser-project-1.9.56) to write the initialization section and track fragments. Its AVC and AAC sample descriptions follow the library's `H264NalConsumingTrack` and `AdtsAacStreamingTrack`. mp4parser is licensed under the Apache License 2.0, bundled in `META-INF/LICENSE-mp4parser.txt`.
