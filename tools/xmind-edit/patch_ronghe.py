# -*- coding: utf-8 -*-
"""Fill 融合通信 under 现有产品 with webrtc-sfu video gateway capabilities."""
import json
import uuid
import zipfile
from pathlib import Path

UNZIP = Path(r"d:\codes\workspace-mayun\webrtc-sfu\tools\xmind-edit\unzip")
OUT = Path(r"d:\项目\物联网\联通IDC机房\设计\联通二期.xmind")
BACKUP = Path(r"d:\项目\物联网\联通IDC机房\设计\联通二期.xmind.bak")


def nid():
	return str(uuid.uuid4())


def topic(title, children=None, notes=None):
	t = {"id": nid(), "title": title}
	if notes:
		t["notes"] = {
			"plain": {"content": notes},
			"realHTML": {"content": notes},
		}
	if children:
		t["children"] = {"attached": children}
	return t


def leaf(title, desc):
	"""L2 function item with one L3 description."""
	return topic(title, [topic(desc)])


# L1 / L2 / L3 — keep scale moderate; cover the real SFU product surface.
TREE = [
	topic("一、多方实时会议", [
		leaf("实时音视频互通", "基于 SFU 转发，多人同时音视频入会，媒体不经终端中转"),
		leaf("会议布局", "支持宫格会议、演讲者模式，适配讨论与主讲场景"),
		leaf("屏幕共享与设备控制", "支持屏幕共享，以及摄像头、麦克风、扬声器切换与码率调节"),
		leaf("会中协作", "支持房间消息、成员列表、房间/单路录制与画面快照"),
	]),
	topic("二、影院协同放映", [
		leaf("片源放映", "房主可播放本地视频或接入网络流，成员同步观看并语音交流"),
		leaf("文档朗读", "支持 Word/文本朗读，文字高亮跟随进度，成员同步收听"),
		leaf("放映控制", "支持暂停/继续、停止放映；创建房间者为默认房主，可由现任房主指定移交"),
	]),
	topic("三、融合媒体接入", [
		leaf("SIP 话机融合", "会议内可呼叫/挂断 SIP 话机，Web 与电话双向通话"),
		leaf("外部流接入", "支持 RTSP、FLV、HLS 等外部流进入房间统一观看"),
		leaf("会中语音翻译", "可按成员选择听译译文（影院放映场景不启用翻译）"),
	]),
	topic("四、多端接入", [
		leaf("Web 会议端", "浏览器加入房间，覆盖会议、影院、呼叫与会控完整能力"),
		leaf("移动与电视端", "Android 手机/智能电视可入会观看与发言，影院场景以观众观看为主"),
	]),
	topic("五、会控与保障", [
		leaf("房间与权限", "支持房间创建加入、房主机制、鉴权令牌、成员移出等基础会控"),
		leaf("连接与体验保障", "支持断线重连、自适应画质，以及背景虚化等会中体验能力"),
	]),
]

NOTES = (
	"视频网关（WebRTC SFU）：面向机房值守与指挥场景的融合通信能力。"
	"以 SFU 实时音视频为核心，叠加影院放映、SIP 话机、外部流接入与多端入会，"
	"支撑值班会商、远程连线与统一观看。"
)


def find(node, title):
	if isinstance(node, dict):
		if node.get("title") == title:
			return node
		for v in node.values():
			r = find(v, title)
			if r:
				return r
	elif isinstance(node, list):
		for i in node:
			r = find(i, title)
			if r:
				return r
	return None


def main():
	content_path = UNZIP / "content.json"
	data = json.loads(content_path.read_text(encoding="utf-8"))
	node = find(data, "融合通信")
	if not node:
		raise SystemExit("未找到主题：融合通信")

	node["notes"] = {
		"plain": {"content": NOTES},
		"realHTML": {"content": NOTES},
	}
	node["children"] = {"attached": TREE}

	content_path.write_text(
		json.dumps(data, ensure_ascii=False, separators=(",", ":")),
		encoding="utf-8",
	)

	# Backup original once
	src_xmind = OUT
	if src_xmind.exists() and not BACKUP.exists():
		BACKUP.write_bytes(src_xmind.read_bytes())

	# Repack as .xmind (zip), preserve other entries
	tmp = OUT.with_suffix(".xmind.tmp")
	with zipfile.ZipFile(tmp, "w", compression=zipfile.ZIP_DEFLATED) as zf:
		for path in UNZIP.rglob("*"):
			if path.is_file():
				arc = path.relative_to(UNZIP).as_posix()
				zf.write(path, arc)
	tmp.replace(OUT)
	print("updated", OUT)
	print("backup", BACKUP if BACKUP.exists() else "(none)")


if __name__ == "__main__":
	main()
