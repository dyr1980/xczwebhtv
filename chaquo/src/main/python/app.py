import os
import requests
from urllib.parse import urljoin
from importlib.machinery import SourceFileLoader
import json


def spider(cache, api, file_name=None):
    name = file_name or os.path.basename(api)
    path = cache + '/' + name
    download(path, api)
    name = name.split('.')[0]
    return SourceFileLoader(name, path).load_module().Spider()


MAX_REDIRECT = 5
DOWNLOAD_TIMEOUT = 10


def download(path, api):
    if api.startswith('http'):
        rsp = redirect(api, 0)
        # 404/500 页面不是脚本，写进缓存会让这个站点永久报错。
        if rsp.status_code >= 400:
            raise ValueError('bad status %s: %s' % (rsp.status_code, api))
        writeFile(path, normalize(rsp.content))
    else:
        writeFile(path, str.encode(api))


def normalize(content):
    # 少数源站脚本是 GBK 编码，按 utf-8 编译会直接语法错误，这里统一转成 utf-8。
    try:
        content.decode('utf-8')
        return content
    except UnicodeDecodeError:
        pass
    for encoding in ('gbk', 'gb18030'):
        try:
            return content.decode(encoding).encode('utf-8')
        except (UnicodeDecodeError, LookupError):
            continue
    return content


def writeFile(path, content):
    with open(path, 'wb') as f:
        f.write(content)


def redirect(url, depth=0):
    if depth > MAX_REDIRECT:
        raise ValueError('too many redirects: ' + url)
    rsp = requests.get(url, allow_redirects=False, verify=False, timeout=DOWNLOAD_TIMEOUT)
    location = rsp.headers.get('Location')
    if location:
        return redirect(urljoin(url, location), depth + 1)
    return rsp


def str2json(content):
    return json.loads(content)


def getDependence(ru):
    result = ru.getDependence()
    return result


def getName(ru):
    result = ru.getName()
    return result


def init(ru, extend):
    ru.init(extend)


def homeContent(ru, filter):
    result = ru.homeContent(filter)
    formatJo = json.dumps(result, ensure_ascii=False)
    return formatJo


def homeVideoContent(ru):
    result = ru.homeVideoContent()
    formatJo = json.dumps(result, ensure_ascii=False)
    return formatJo


def categoryContent(ru, tid, pg, filter, extend):
    result = ru.categoryContent(tid, pg, filter, str2json(extend))
    formatJo = json.dumps(result, ensure_ascii=False)
    return formatJo


def detailContent(ru, array):
    result = ru.detailContent(str2json(array))
    formatJo = json.dumps(result, ensure_ascii=False)
    return formatJo


def searchContent(ru, key, quick, pg="1"):
    result = ru.searchContent(key, quick, pg)
    formatJo = json.dumps(result, ensure_ascii=False)
    return formatJo


def playerContent(ru, flag, id, vipFlags):
    result = ru.playerContent(flag, id, str2json(vipFlags))
    formatJo = json.dumps(result, ensure_ascii=False)
    return formatJo


def liveContent(ru, url):
    result = ru.liveContent(url)
    return result


def localProxy(ru, param):
    result = ru.localProxy(str2json(param))
    return result


def action(ru, action):
    result = ru.action(action)
    formatJo = json.dumps(result, ensure_ascii=False)
    return formatJo


def destroy(ru):
    ru.destroy()


def run():
    pass


if __name__ == '__main__':
    run()
