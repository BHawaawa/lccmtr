"""Rebuild the cab sound bank from 铁路TAP ZTD CIR LJK音频.wav (requires FFmpeg)."""
import argparse
import json
from pathlib import Path
import subprocess
import tempfile
import wave

# Absolute seconds, one utterance per event. The recording often repeats a phrase.
CLIPS = {
    'atp_control_speed': (5.96, 7.18),          # S01
    'atp_overspeed': (11.51, 14.36),            # S02
    'atp_decelerate': (20.36, 21.10),           # S03
    'atp_brake_complete': (27.83, 28.74),       # S04
    'atp_release_allowed': (31.78, 33.12),      # S05
    'atp_target_speed_changed': (36.16, 36.71), # S06
    'atp_text_info': (39.02, 39.58),            # S07, NOT S08 at 42.31
    'atp_level_change': (45.04, 46.39),         # S09
    'atp_left_platform': (58.19, 59.57),        # S11
    'atp_right_platform': (66.93, 68.30),       # S12
    'atp_stop_attention': (73.22, 74.56),       # S13
    'atp_guidance_confirm': (90.06, 91.42),     # S16
    'lkj_green': (279.88, 281.17),
    'lkj_green_yellow': (282.38, 284.49),
    'lkj_yellow': (288.66, 290.76),
    'lkj_yellow2': (294.75, 296.91),
    'lkj_double_yellow': (300.91, 303.97),
    'lkj_red_yellow': (308.41, 310.91),
    'lkj_red': (315.17, 317.46),
    'lkj_white': (321.01, 322.29),
    'lkj_monitor': (325.67, 327.17),
    'lkj_slow': (366.21, 367.96),
    'lkj_vigilance': (375.81, 377.29),
    'lkj_service': (380.22, 381.49),
    'lkj_emergency': (390.44, 391.72),
}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('wav', type=Path)
    source = parser.parse_args().wav
    assets = Path(__file__).resolve().parents[1] / 'src/main/resources/assets/lccmtr'
    events = json.loads((assets / 'sounds.json').read_text(encoding='utf-8'))
    with wave.open(str(source)) as audio:
        if abs(audio.getnframes() / audio.getframerate() - 577.318) > 0.1:
            parser.error('Expected the 09:37.318 recording')
    dest = assets / 'sounds'
    dest.mkdir(exist_ok=True)
    with tempfile.TemporaryDirectory(dir=dest) as tmp:
        for name, (start, end) in CLIPS.items():
            if 'lccmtr:' + name not in events[name]['sounds']:
                raise ValueError(name)
            duration = end - start
            subprocess.run(['ffmpeg', '-v', 'error', '-ss', str(start), '-i', str(source),
                            '-t', f'{duration:.3f}', '-ac', '1', '-af',
                            f'afade=in:d=0.01,afade=out:st={duration-0.015:.3f}:d=0.015',
                            '-c:a', 'libvorbis', '-q:a', '6', str(Path(tmp) / (name + '.ogg'))], check=True)
        for clip in Path(tmp).glob('*.ogg'):
            clip.replace(dest / clip.name)


if __name__ == '__main__':
    main()
