import fs from 'fs'

const src = fs.readFileSync(
  new URL('../../webrtc-sfu-module-java/webrtc-sfu-server/src/main/resources/static/index.html', import.meta.url),
  'utf8'
)
const marker = '<script src="sfu-client.js"></script>'
const inline = src.indexOf('<script>', src.indexOf(marker))
const end = src.lastIndexOf('</script>')
const body = src.slice(inline + '<script>'.length, end).trim()
fs.writeFileSync(new URL('../src/demo/page.js', import.meta.url),
  "import { SfuClient } from '../sdk/sfu-client.js';\n" + body + '\n')
const html = src.slice(0, src.indexOf(marker))
  + '<script type="module" src="../src/demo/page.js"></script>\n</body>\n</html>\n'
fs.writeFileSync(new URL('../demo/index.html', import.meta.url), html)
const page = fs.readFileSync(new URL('../src/demo/page.js', import.meta.url), 'utf8')
if (!page.includes('呼叫失败') || !html.includes('SIP 呼叫')) {
  throw new Error('encoding check failed')
}
console.log('demo extracted')
