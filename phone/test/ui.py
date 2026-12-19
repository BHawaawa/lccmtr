from pathlib import Path
from playwright.sync_api import sync_playwright
import json
import os
import re

version = re.search(r'^mod_version=([0-9.]+)', Path('gradle.properties').read_text('utf8'), re.M)[1]
with sync_playwright() as pl:
    b=pl.chromium.launch(executable_path=os.getenv('CAB_CHROMIUM'))
    page=b.new_page(viewport={'width':844,'height':390},has_touch=True,is_mobile=True)
    errors=[]
    page.on('pageerror',lambda e:errors.append(str(e)))
    page.add_init_script('window.messages=[]; window.AndroidCab={version:()=>"' + version + '", command:s=>messages.push(s),connect:s=>messages.push(s),cancel:()=>messages.push("close")}')
    page.goto(Path('build/phone/assets/index.html').resolve().as_uri())
    page.evaluate('receiveCab("host","192.168.1.24 ' + version + '")')
    page.evaluate('document.fonts.ready')
    page.screenshot(path='build/phone-home.png')
    page.locator('#hosts button').tap(timeout=2000)
    assert page.locator('#pairHint').is_hidden()
    page.evaluate('receiveCab("pair","01234567")')
    assert page.locator('#pairHint').is_visible()
    assert page.locator('#code').inner_text() == '/lccmtr bind 01234567'
    assert page.locator('#pair').evaluate('el => el.scrollWidth <= el.clientWidth && el.scrollHeight <= el.clientHeight')
    page.screenshot(path='build/phone-pair.png')
    frame=dict(generation=21,lock='',status='',limit=80,doors=0,side=0,aspect=1,stop=False,error='',info='238M',reading=dict(mode='手动调车',meters=238,speed=45.2,power=3,routeName='2号线',target='中央公园',currentStation='东湖',nextStation='中央公园'),options=[dict(destination=str(i),angle=i-1,speed=60,remaining=18,signal=i) for i in range(3)],selected=1,preview=[
        dict(distance=0,label='',signal=3,flags=0,limit=80),
        dict(distance=18,label='',signal=1,flags=2,limit=60),
        dict(distance=90,label='',signal=1,flags=0,limit=60),
        dict(distance=110,label='',signal=2,flags=0,limit=40),
        dict(distance=215,label='中央公园',signal=3,flags=5,limit=35),
        dict(distance=352,label='',signal=0,flags=0,limit=60)])
    def send(): page.evaluate('s=>receiveCab("frame",s)',json.dumps(frame,ensure_ascii=False))
    send();page.evaluate('document.fonts.ready');send()
    page.screenshot(path='build/phone-ui.png')
    assert page.locator('#choices').is_visible()
    assert page.locator('#nearest').inner_text() == '黄·注意' and page.locator('#signalDistance').inner_text() == '18 m'
    def tab(name):
        page.locator(f'#tabs button[aria-controls="{name}"]').tap(timeout=1000)
        send()
        assert page.locator('#'+name).is_visible()
    tab('preview')
    assert page.locator('.block').count()==5 and page.locator('.block .limit').all_inner_texts()==['80','60','40','35','60']
    assert '道岔' in page.locator('#timeline').inner_text() and '中央公园' in page.locator('#timeline').inner_text()
    page.screenshot(path='build/phone-signals.png')
    page.locator('#timeline').evaluate('el => el.scrollTop = 22')
    frame['preview'][1]['distance']=16; send()
    assert page.locator('#timeline').evaluate('el => el.scrollTop')>0 and page.locator('#signalDistance').inner_text() == '16 m'
    tab('train');page.screenshot(path='build/phone-train.png')
    assert '238 m' in page.locator('#train').inner_text() and '全部关闭' in page.locator('#train').inner_text()
    tab('planning')
    assert page.locator('#planPanel').is_visible() and page.locator('#branches').is_hidden()
    tab('choices')
    page.locator('#choices button').first.tap(timeout=1000);send()  # Simulate a delayed selection echo
    page.locator('#ahead').tap(timeout=1000);send()
    assert page.locator('#preview').is_visible() and '左切' in page.locator('#confirm').inner_text()
    tab('choices')
    assert page.locator('#branches button').first.get_attribute('aria-pressed')=='true'
    tab('preview')
    page.locator('#confirm').tap(timeout=1000)
    page.locator('#eb').tap(timeout=1000);page.locator('#neutral').tap(timeout=1000)
    track=page.locator('#track')
    marks=page.locator('#marks div')
    assert marks.count()==18 and marks.first.inner_text().startswith('P9')
    for power in [7,8,9]:
        track.tap(position={'x':25,'y':max(1,track.bounding_box()['height']*(9-power)/17)},timeout=1000)
        assert page.locator('#notch').inner_text()==f'P{power}'
        frame['reading']['power']=power;send()
        assert track.get_attribute('aria-valuenow')==str(power)
    assert page.locator('#grip').evaluate('el => el.style.top') == '0%'
    page.screenshot(path='build/phone-p9.png')
    frame['reading']['mode']='手动驾驶';frame['options']=[];send();page.locator('#ato').tap(timeout=1000)
    frame['reading'].update(speed=0,power=0);send();page.locator('#left').tap(timeout=1000);frame.update(doors=100,side=1);send()
    track.tap(position={'x':25,'y':1},timeout=1000)
    assert page.locator('#notch').inner_text()=='N'
    page.locator('#left').tap(timeout=1000)
    frame.update(doors=0,side=0);send();page.locator('#right').tap(timeout=1000)
    frame.update(doors=100,side=2);send();page.locator('#right').tap(timeout=1000)
    frame.update(doors=0,side=0);send()
    rect=page.locator('#track').bounding_box()
    x,y=rect['x']+rect['width']/2,rect['y']
    page.mouse.move(x,y+rect['height']*9/17);page.mouse.down()
    page.mouse.move(x,y+rect['height']*14/17);page.mouse.up()
    page.mouse.move(x,y+rect['height']-1);page.mouse.down()
    for power in range(-7,10):
        page.mouse.move(x,y+rect['height']*(9-power)/17)
        assert track.get_attribute('aria-valuenow')==str(power)
    page.mouse.up()
    page.set_viewport_size({'width':640,'height':360}); send(); page.screenshot(path='build/phone-640.png')
    frame['reading']['mode']='手动调车'
    frame['options']=[dict(destination=str(i),angle=i-1,speed=100,remaining=723,signal=i%4) for i in range(6)]
    frame['generation']+=1;send()
    assert page.locator('#preview').is_visible()  # Explicit choice survives newly arriving options.
    tab('choices');page.screenshot(path='build/phone-choices-640.png')
    assert page.locator('#branches').evaluate('el => el.scrollWidth <= el.clientWidth && el.scrollHeight > el.clientHeight')
    frame['selected']=5;frame['generation']+=1;send()
    assert page.locator('#branches').evaluate('el => el.scrollTop > 0 && el.lastElementChild.getBoundingClientRect().bottom <= el.getBoundingClientRect().bottom + 1')
    page.locator('#branches').evaluate('el => el.scrollTop = 0');send()
    assert page.locator('#branches').evaluate('el => el.scrollTop == 0')
    tab('preview');frame['preview']=[];send()
    assert '暂无前方信号' in page.locator('#timeline').inner_text() and '无信号' in page.locator('#nearest').inner_text()
    frame.update(error='信号数据异常',lock='信号数据异常');send()
    assert '信号数据异常' in page.locator('#timeline').inner_text() and page.locator('#confirm').is_disabled()
    frame.update(error='',lock='');send()
    page.wait_for_timeout(1700);assert page.locator('#eb').is_disabled() and '超时' in page.locator('#nearest').inner_text()
    frame.update(lock='请持驾驶钥匙进入允许手动驾驶的列车',reading=None)
    send();assert page.locator('#left').is_disabled() and page.locator('#neutral').is_disabled()
    page.evaluate('receiveCab("offline","")')
    assert page.locator('#browse').is_visible()
    print(page.evaluate('messages'),errors)
    assert not errors
    assert page.evaluate('messages')==['192.168.1.24','21:select:0','21:confirm:0','21:notch:-8','21:notch:0','21:notch:7','21:notch:8','21:notch:9','21:ato:0','21:open:1','21:notch:0','21:close:1','21:open:2','21:close:2','21:notch:0','21:notch:-5'] + [f'21:notch:{n}' for n in range(-8,10)]
    b.close()
