/** Read a .txt or .docx file into plain text in the browser. */

export async function readDocumentFile(file) {
  const name = (file && file.name) || ''
  const lower = name.toLowerCase()
  if (lower.endsWith('.doc') && !lower.endsWith('.docx')) {
    throw new Error('旧版 .doc 请另存为 .docx 或 .txt')
  }
  if (lower.endsWith('.docx')) {
    return textFromDocx(await file.arrayBuffer())
  }
  if (lower.endsWith('.txt') || file.type === 'text/plain') {
    return decodeText(await file.arrayBuffer())
  }
  throw new Error('请选择 .docx 或 .txt 文件')
}

function decodeText(buffer) {
  const bytes = new Uint8Array(buffer)
  let start = 0
  if (bytes.length >= 3 && bytes[0] === 0xef && bytes[1] === 0xbb && bytes[2] === 0xbf) {
    start = 3
  }
  try {
    return new TextDecoder('utf-8', { fatal: true }).decode(bytes.subarray(start)).replace(/^\uFEFF/, '')
  }
  catch (e) {
    return new TextDecoder('gbk').decode(bytes).replace(/^\uFEFF/, '')
  }
}

async function textFromDocx(buffer) {
  const bytes = new Uint8Array(buffer)
  const xml = await documentXml(bytes)
  return textFromDocumentXml(xml)
}

export function textFromDocumentXml(xml) {
  const parts = []
  const re = /<w:p\b[^>]*>|<w:tab\s*\/>|<w:br\s*\/>|<w:t\b[^>]*>([^<]*)<\/w:t>/g
  let match
  while ((match = re.exec(xml))) {
    if (match[0].startsWith('<w:p')) {
      if (parts.length) {
        parts.push('\n')
      }
    }
    else if (match[0].startsWith('<w:tab')) {
      parts.push('\t')
    }
    else if (match[0].startsWith('<w:br')) {
      parts.push('\n')
    }
    else {
      parts.push(decodeXml(match[1] || ''))
    }
  }
  return parts.join('').replace(/\n{3,}/g, '\n\n').trim()
}

function decodeXml(value) {
  return value.replace(/&(#x?[0-9a-fA-F]+|[a-zA-Z]+);/g, (all, body) => {
    if (body[0] === '#') {
      const code = body[1] === 'x' || body[1] === 'X'
        ? parseInt(body.slice(2), 16)
        : parseInt(body.slice(1), 10)
      return Number.isFinite(code) ? String.fromCodePoint(code) : all
    }
    const named = { amp: '&', lt: '<', gt: '>', quot: '"', apos: "'" }
    return named[body] || all
  })
}

async function documentXml(bytes) {
  const eocd = findEocd(bytes)
  const count = u16(bytes, eocd + 10)
  let offset = u32(bytes, eocd + 16)
  for (let i = 0; i < count; i++) {
    if (u32(bytes, offset) !== 0x02014b50) {
      throw new Error('无法解析这个 Word 文件')
    }
    const method = u16(bytes, offset + 10)
    const compSize = u32(bytes, offset + 20)
    const nameLen = u16(bytes, offset + 28)
    const extraLen = u16(bytes, offset + 30)
    const commentLen = u16(bytes, offset + 32)
    const localOff = u32(bytes, offset + 42)
    const name = new TextDecoder('utf-8').decode(bytes.subarray(offset + 46, offset + 46 + nameLen))
    offset += 46 + nameLen + extraLen + commentLen
    if (!name.replace(/\\/g, '/').toLowerCase().endsWith('word/document.xml')) {
      continue
    }
    const localNameLen = u16(bytes, localOff + 26)
    const localExtraLen = u16(bytes, localOff + 28)
    const dataOff = localOff + 30 + localNameLen + localExtraLen
    const data = bytes.subarray(dataOff, dataOff + compSize)
    const raw = method === 0 ? data : await inflateRaw(data, method)
    return new TextDecoder('utf-8').decode(raw)
  }
  throw new Error('文件里没有正文，请另存为 docx')
}

function findEocd(bytes) {
  const min = Math.max(0, bytes.length - 22 - 65536)
  for (let i = bytes.length - 22; i >= min; i--) {
    if (bytes[i] === 0x50 && bytes[i + 1] === 0x4b && bytes[i + 2] === 0x05 && bytes[i + 3] === 0x06) {
      return i
    }
  }
  throw new Error('这不是有效的 docx 文件')
}

async function inflateRaw(data, method) {
  if (method !== 8) {
    throw new Error('无法解析这个 Word 文件的压缩方式')
  }
  if (typeof DecompressionStream !== 'function') {
    throw new Error('当前浏览器无法读取 docx')
  }
  const stream = new Blob([data]).stream().pipeThrough(new DecompressionStream('deflate-raw'))
  return new Uint8Array(await new Response(stream).arrayBuffer())
}

function u16(bytes, offset) {
  return bytes[offset] | (bytes[offset + 1] << 8)
}

function u32(bytes, offset) {
  return (bytes[offset] | (bytes[offset + 1] << 8) | (bytes[offset + 2] << 16) | (bytes[offset + 3] << 24)) >>> 0
}
