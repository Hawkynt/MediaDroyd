#!/usr/bin/env bash
# Writes src/test/resources/disc: a DVD-Video authored by dvdauthor and spumux, a Blu-ray by tsMuxer, and images of
# them and of a plain Joliet folder by mkisofs. Needs ffmpeg (with the dvdvideo demuxer and the bluray protocol, which
# are the oracles), dvdauthor, spumux, tsmuxer and mkisofs on the PATH. Run from core/library.
set -euo pipefail
out="$(pwd)/src/test/resources/disc"
work="$(mktemp -d "${TMPDIR:-$HOME}/disc-fixtures.XXXXXX")"
trap 'rm -rf "$work"' EXIT
cd "$work"

# DVD: title 1 of 12 s with chapters at 0, 4 and 8 s, AC-3 English, MPEG audio German, a French subpicture;
# title 2 of 5 s in a title set of its own.
ffmpeg -v error -f lavfi -i color=c=navy:size=720x576:rate=25 -f lavfi -i anullsrc=r=48000:cl=mono \
  -f lavfi -i anullsrc=r=48000:cl=stereo -t 12 -map 0 -map 1 -map 2 -target pal-dvd -b:v 200k -maxrate 400k \
  -c:a:0 ac3 -c:a:1 mp2 -b:a 64k -aspect 16:9 main.mpg
ffmpeg -v error -f lavfi -i color=c=green:size=720x576:rate=25 -f lavfi -i anullsrc=r=48000:cl=mono -t 5 \
  -map 0 -map 1 -target pal-dvd -b:v 200k -maxrate 400k -b:a 64k short.mpg
ffmpeg -v error -f lavfi -i color=c=black@0.0:size=720x576,format=rgba -frames:v 1 \
  -vf "drawbox=x=200:y=480:w=320:h=40:color=white:t=fill" -update 1 sub.png
cat > subs.xml <<'EOF'
<subpictures><stream><spu start="00:00:01.00" end="00:00:04.00" image="sub.png" force="no"/></stream></subpictures>
EOF
spumux -s 0 subs.xml < main.mpg > main_sub.mpg
cat > dvd.xml <<'EOF'
<dvdauthor dest="DVD">
 <vmgm />
 <titleset><titles>
  <video format="pal" aspect="16:9"/><audio lang="en"/><audio lang="de"/><subpicture lang="fr"/>
  <pgc><vob file="main_sub.mpg" chapters="0,00:00:04,00:00:08"/></pgc>
 </titles></titleset>
 <titleset><titles><video format="pal"/><pgc><vob file="short.mpg" chapters="0"/></pgc></titles></titleset>
</dvdauthor>
EOF
VIDEO_FORMAT=PAL dvdauthor -x dvd.xml
mkisofs -quiet -dvd-video -udf -V TESTDVD -o dvd.iso DVD
mkdir -p "$out/dvd"
for f in DVD/VIDEO_TS/*; do gzip -9 -n -c "$f" > "$out/dvd/$(basename "$f").gz"; done
gzip -9 -n -c dvd.iso > "$out/dvd.iso.gz"
ffprobe -v error -f dvdvideo -title 1 -show_entries format=duration:stream=id,codec_name:stream_tags=language:chapter=start_time \
  -of compact DVD

# Blu-ray: playlist 0 of 200 s (the clip from 600 s to 800 s) with chapters at 0, 60 and 150 s, two AC-3 tracks
# (English, German) and French PGS subtitles; playlist 1 a short extra.
ffmpeg -v error -f lavfi -i color=c=navy:size=640x360:rate=24 -t 200 -c:v libx264 -preset ultrafast -crf 51 \
  -pix_fmt yuv420p -bsf:v h264_mp4toannexb -x264-params keyint=48:bframes=0 v.h264
ffmpeg -v error -f lavfi -i anullsrc=r=48000:cl=stereo -t 200 -c:a ac3 -b:a 32k en.ac3
cp en.ac3 de.ac3
ffmpeg -v error -f lavfi -i color=c=green:size=640x360:rate=24 -t 3 -c:v libx264 -preset ultrafast -crf 51 \
  -pix_fmt yuv420p -bsf:v h264_mp4toannexb -x264-params keyint=24:bframes=0 x.h264
printf '1\n00:00:01,000 --> 00:00:03,000\nHello\n\n2\n00:00:05,000 --> 00:00:07,000\nWorld\n' > fr.srt
cat > main.meta <<EOF
MUXOPT --blu-ray --custom-chapters=00:00:00.000;00:01:00.000;00:02:30.000
V_MPEG4/ISO/AVC, "$work/v.h264", fps=24
A_AC3, "$work/en.ac3", lang=eng
A_AC3, "$work/de.ac3", lang=deu
S_TEXT/UTF8, "$work/fr.srt", font-name="Noto Sans", font-size=48, font-color=0xffffffff, lang=fra, video-width=640, video-height=360, fps=24
EOF
printf 'MUXOPT --blu-ray --mplsOffset=1 --m2tsOffset=1\nV_MPEG4/ISO/AVC, "%s/x.h264", fps=24\nA_AC3, "%s/en.ac3", lang=eng\n' \
  "$work" "$work" > extra.meta
tsmuxer main.meta BD
tsmuxer extra.meta BD
ffprobe -v error -playlist 0 -show_entries format=duration:stream=id,codec_name -of compact "bluray:$work/BD"
mkdir -p "$out/bd/PLAYLIST" "$out/bd/CLIPINF"
cp BD/BDMV/index.bdmv BD/BDMV/MovieObject.bdmv "$out/bd/"
cp BD/BDMV/PLAYLIST/*.mpls "$out/bd/PLAYLIST/"
cp BD/BDMV/CLIPINF/*.clpi "$out/bd/CLIPINF/"
# The start of the main clip, for its program map.
head -c $((192 * 64)) BD/BDMV/STREAM/00000.m2ts | gzip -9 -n > "$out/bd-head.m2ts.gz"

# The image keeps the streams' sizes, not their pictures: zeros pack to nothing.
rm -rf BD/BDMV/BACKUP BD/BDMV/AUXDATA BD/BDMV/BDJO BD/BDMV/JAR BD/BDMV/META BD/CERTIFICATE
ls -l BD/BDMV/STREAM
for f in BD/BDMV/STREAM/*.m2ts; do size=$(stat -c %s "$f"); rm "$f"; truncate -s "$size" "$f"; done
mkisofs -quiet -udf -V TESTBD -o bd.iso BD
gzip -9 -n -c bd.iso > "$out/bd.iso.gz"

# ISO 9660 with Joliet names and no UDF.
mkdir -p jol/"Film Folder"
printf 'hello joliet' > jol/"Film Folder/A long name.txt"
head -c 5000 /dev/zero | tr '\0' 'z' > jol/data.bin
mkisofs -quiet -J -V JOLIET -o joliet.iso jol
gzip -9 -n -c joliet.iso > "$out/joliet.iso.gz"
