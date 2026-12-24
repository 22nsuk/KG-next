> KG-next fork: [한국어 기본 문서](README.md). Build/install status and engine-patch requirements are documented there; inherited platform claims are not new KG-next acceptance results.

ยุติการรองรับเอนจิน Leela (รวม 0.11.0), Leela Zero/leelaz, SAI และ Pachi แล้ว เมื่อเอนจินเหล่านี้แจ้งชื่อตอนเริ่มทำงาน โปรแกรมจะปิดการเชื่อมต่อ แสดงเหตุผล และไม่เริ่มใหม่อัตโนมัติ ใช้กฎเดียวกันกับเอนจินหลัก เอนจินเปรียบเทียบ การโหลดล่วงหน้า และการแข่งระหว่างเอนจิน การตั้งค่าเอนจินและผลวิเคราะห์ SGF ที่บันทึกไว้จะยังคงอยู่ โปรดเลือก KataGo หรือเอนจินอื่นที่รองรับ เส้นทาง GTP ทั่วไปของเอนจินอื่น เช่น Sayuri ยังคงอยู่

<p align="center">
  <img src="assets/hero-english.svg" alt="KG-next" width="100%" />
</p>

<p align="center">
  <a href="https://github.com/22nsuk/KG-next/releases"><img src="https://img.shields.io/github/v/release/22nsuk/KG-next?display_name=tag&label=Release&color=111111" alt="Release"></a>
  <a href="https://github.com/22nsuk/KG-next/stargazers"><img src="https://img.shields.io/github/stars/22nsuk/KG-next?style=flat&color=444444" alt="Stars"></a>
  <a href="https://github.com/22nsuk/KG-next/releases"><img src="https://img.shields.io/github/downloads/22nsuk/KG-next/total?label=Downloads&color=666666" alt="Downloads"></a>
  <a href="https://goagent.top/"><img src="https://img.shields.io/badge/Upstream-LizzieYzy%20Next-0b6b3a" alt="LizzieYzy Next (upstream)"></a>
  <img src="https://img.shields.io/badge/Platforms-Windows%20%7C%20macOS%20%7C%20Linux-888888" alt="Platforms">
</p>

<p align="center">
  <a href="README_ZH_CN.md">简体中文</a> · <a href="README_ZH_TW.md">繁體中文</a> · <a href="README_EN.md">English</a> · <a href="README_JA.md">日本語</a> · <a href="README_KO.md">한국어</a> · ภาษาไทย
</p>

<p align="center">
  <strong>KG-next คือสาขา lizzieyzy ที่ยังได้รับการดูแล สำหรับผู้เล่นที่ใช้ KataGo ทบทวนเกมโกะ</strong><br/>
  รองรับการดึงเกมด้วยชื่อเล่น Fox การวิเคราะห์ทั้งกระดานอย่างรวดเร็ว กราฟอัตราชนะใหม่ และภาพรวมด้านล่าง พร้อมเวอร์ชันสำหรับ Windows, macOS และ Linux
</p>

<p align="center">
  <a href="https://goagent.top/"><strong>โปรเจกต์ต้นทาง: LizzieYzy Next</strong></a>
  ·
  <a href="https://github.com/22nsuk/KG-next/releases"><strong>รุ่นเผยแพร่ KG-next</strong></a>
  ·
  <a href="docs/INSTALL.md"><strong>คู่มือติดตั้ง</strong></a>
  ·
  <a href="docs/TROUBLESHOOTING.md"><strong>คำถามที่พบบ่อย</strong></a>
</p>

> [!NOTE]
> ดาวน์โหลด KG-next จาก [รุ่นเผยแพร่ KG-next](https://github.com/22nsuk/KG-next/releases) โดยเลือกเฉพาะไฟล์ที่มีอยู่ในรุ่นนั้น เว็บไซต์และไฟล์ดาวน์โหลดของโปรเจกต์ต้นทางเป็นของ LizzieYzy Next ไม่ใช่ KG-next

> [!TIP]
> [รายงานบั๊ก](https://github.com/22nsuk/KG-next/issues/new?template=bug_report.yml) · [รายงานผลการติดตั้ง](https://github.com/22nsuk/KG-next/issues/new?template=installation_report.yml) · [เสนอฟีเจอร์](https://github.com/22nsuk/KG-next/issues/new?template=feature_request.yml)
>
> ใช้แบบฟอร์ม Issue เหล่านี้เพื่อรายงานบั๊ก แจ้งผลการติดตั้ง และเสนอฟีเจอร์ หากมีคำถามเรื่องวิธีใช้งาน ให้เริ่มจาก [หน้าขอความช่วยเหลือ](SUPPORT.md)

## เปิดแล้วทำอะไรได้ทันที

| คุณต้องการทำอะไร | โปรเจกต์นี้จัดการอย่างไร |
| --- | --- |
| ดึงเกม Fox สาธารณะล่าสุด | ใส่ชื่อเล่น Fox โดยตรง โปรแกรมจะจับคู่บัญชีและดึงเกมให้ |
| ดูแนวโน้มทั้งกระดานอย่างรวดเร็ว | การวิเคราะห์ทั้งกระดานรวดเร็ว ไม่ต้องคลิกทีละหมาก |
| ค้นหาจังหวะสำคัญอย่างรวดเร็ว | กราฟอัตราชนะใหม่และภาพรวม heatmap ด้านล่าง เห็นปัญหาใหญ่ได้ทันที |
| ลดผลกระทบของกราฟด่วนต่อเอนจินหลัก | ดาวน์โหลดโมเดลขนาดเล็กอย่างเป็นทางการ 38 MB ได้ตามต้องการจาก `KataGo การตั้งค่าอัตโนมัติ -> จัดการโมเดล` โมเดลจะทำงานเฉพาะตอนเติมช่วงที่ขาดในกราฟเกมและคืน GPU ก่อนการวิเคราะห์หลัก |
| การตั้งค่าน้อย | แพ็กเกจแนะนำมาพร้อม KataGo, น้ำหนักเริ่มต้น และ auto setup ครั้งแรก |
| ไม่อยากติดตั้ง | Windows แนะนำแพ็กเกจ `portable.zip` ก่อน |
| ซิงก์กระดาน | แพ็กเกจหลักสำหรับ Windows มี `readboard.exe` แบบเนทีฟมาให้ |
| ต้องการพลังประมวลผลมากกว่าเครื่องนี้ | เปิด `การตั้งค่า -> คอมพิวเตอร์ระยะไกล` แล้ววางลิงก์ `ws`/`wss` ที่เข้ากันได้กับ KaTrain จากเซิร์ฟเวอร์ KataGo ของคุณเอง หรือนำเข้าโค้ด QR ของลิงก์นั้น |

สลับกลับไปใช้เอนจินในเครื่องได้ทุกเมื่อจากหน้าต่างเดียวกัน

หากมีเซิร์ฟเวอร์ Linux x86_64 ที่ใช้ NVIDIA GPU แต่ยังไม่มีลิงก์ `WSS` ให้ใช้ [KataGo Remote One-Click](https://github.com/wimi321/katago-remote-one-click) เพียงเรียกคำสั่งเดียวบนเซิร์ฟเวอร์เพื่อสร้างลิงก์เข้ารหัสและคิวอาร์โค้ด จากนั้นวางหรือนำเข้าใน `คอมพิวเตอร์ระยะไกล -> คอมพิวเตอร์ที่ตั้งค่าเอง` โดยไม่ต้องเปิดพอร์ตรับสาธารณะ

## เลือกดาวน์โหลดตัวไหน

<p align="center">
  <img src="assets/package-guide.svg" alt="คู่มือเลือกแพ็กเกจ KG-next" width="100%" />
</p>

| สถานการณ์ของคุณ | คีย์เวิร์ดไฟล์ที่ควรหา |
| --- | --- |
| Windows, การ์ดจอ NVIDIA RTX 20/30/40/50, แนะนำ, portable | `*windows-x64-nvidia-cuda12-portable.zip` |
| Windows, การ์ดจอ NVIDIA RTX 20/30/40/50, ต้องการตัวติดตั้ง | `*windows-x64-nvidia-cuda12-installer.exe` |
| Windows, การ์ดจอ AMD / Intel / NVIDIA รุ่นเก่า, portable | `*windows-x64-opencl-portable.zip` |
| Windows, การ์ดจอ AMD / Intel / NVIDIA รุ่นเก่า, ต้องการตัวติดตั้ง | `*windows-x64-opencl-installer.exe` |
| Windows, ไม่มี GPU ที่เหมาะสมหรือเวอร์ชัน GPU เริ่มไม่ได้, ใช้ CPU | `*windows-x64-cpu-portable.zip` |
| Windows, ใช้ CPU, ต้องการตัวติดตั้ง | `*windows-x64-cpu-installer.exe` |
| Windows, RTX 30 หรือต่ำกว่า, เลือกติดตั้ง TensorRT | เริ่มจากแพ็กเกจ NVIDIA แล้วติดตั้ง TensorRT ใน `KataGo การตั้งค่าอัตโนมัติ` |
| Windows, Intel GPU/NPU, ทดสอบ OpenVINO | `*windows-x64-experimental-openvino-portable.zip` |
| Windows, AMD GPU ที่รองรับ, ทดสอบ ROCm | เลือก `*windows-x64-experimental-rocm-*-portable.zip` ที่ตรงกัน |
| Windows, ตั้งค่าเอนจินเอง, portable | `*windows-x64-without-engine-portable.zip` |
| Windows, ตั้งค่าเอนจินเอง, ต้องการตัวติดตั้ง | `*windows-x64-without-engine-installer.exe` |
| macOS Apple Silicon | `*macos-arm64-metal.dmg` |
| Linux | `*linux-x64-cpu.zip` |

แพ็กเกจฉบับเต็มสำหรับแบ็กเอนด์ CPU, OpenCL, CUDA, TensorRT และ Metal รวมถึงแพ็กเกจ Linux ใช้ KataGo `v1.18.2` ยกเว้นแพ็กเกจ Windows NVIDIA (CUDA 12.8 และ CUDA 13.2) ที่ใช้ KataGo `v1.19.0` ซึ่งสร้างจาก [22nsuk/KataGo](https://github.com/22nsuk/KataGo) ส่วน Linux NVIDIA ยังคงใช้ CUDA 12.1 เพื่อความเข้ากันได้ของสภาพแวดล้อม

โมเดลเริ่มต้นคือ `kata1-tf3-b11c768-s12652M-d6659M.bin.gz` ดูรายละเอียดใน `src/main/resources/katago-assets.json` การเปลี่ยนแปลงนี้ยังไม่ได้ทดสอบประสิทธิภาพ GPU ของโมเดลนี้

หมายเหตุ NVIDIA และ TensorRT:

- `KataGo การตั้งค่าอัตโนมัติ` ตรวจหา NVIDIA GPU และ Compute Capability แล้วแนะนำว่า TensorRT เหมาะหรือไม่ หากตรวจหาไม่สำเร็จยังติดตั้งด้วยตนเองได้
- RTX 40/50 ใช้ CUDA เป็นค่าเริ่มต้น ส่วน TensorRT เป็นตัวเลือกสำหรับ RTX 30 หรือต่ำกว่า
- ไดรเวอร์ NVIDIA `570.65` ขึ้นไปโหลดได้โดยตรง รุ่น `528.33–570.64` จะทดสอบ inference ขนาดเล็กหนึ่งครั้งเมื่อเปิดครั้งแรก ส่วนรุ่นเก่ากว่าจะแสดงสถานะการแก้ไข
- การ์ด GTX 10 หรือต่ำกว่าควรใช้ OpenCL หาก OpenCL ไม่เสถียรให้เปลี่ยนเป็น `*windows-x64-cpu-portable.zip`

## เริ่มต้นใน 3 ขั้นตอน

1. ไปที่ [รุ่นเผยแพร่ KG-next](https://github.com/22nsuk/KG-next/releases) และเลือกแพ็กเกจที่เหมาะกับระบบของคุณ
2. เปิด `Fox Kifu` แล้วใส่ชื่อเล่น Fox
3. หลังจากดึงเกมแล้ว ให้รันการวิเคราะห์ทั้งกระดานรวดเร็ว ใช้กราฟอัตราชนะและภาพรวมด้านล่างเพื่อหาจังหวะสำคัญ

<p align="center">
  <a href="assets/fox-id-demo.gif">
    <img src="assets/fox-id-demo-cover.png" alt="ตัวอย่างการดึงเกมด้วยชื่อเล่น Fox ใน KG-next" width="100%" />
  </a>
</p>

<p align="center">
  หาก GIF บน GitHub เล่นช้า ให้คลิกรูปด้านบนเพื่อเปิดภาพเคลื่อนไหวทั้งหมด
</p>

## ค้นหาฟังก์ชันและการตั้งค่า

คลิกปุ่มค้นหาบนแถบด้านบน หรือกด `Ctrl+K` (`Command+K` บน macOS) ค้นหาแบบออฟไลน์ด้วยชื่อฟังก์ชันในภาษาใดก็ได้ที่รองรับ หากช่องค้นหาว่าง ให้กดลูกศรลงหรือเลือก **ดูฟังก์ชันทั้งหมด** เพื่อดูรายการทั้งหมดแยกตามหมวดหมู่ ใช้ปุ่มลูกศรเลือกรายการ หลังยืนยันตัวเลือกจาก IME แล้ว ต้องกด `Enter` อีกครั้งเป็นการกระทำแยกต่างหากจึงจะเปิดรายการนั้น ผลลัพธ์ประเภทเมนูและกล่องโต้ตอบจะเปิดจุดเข้าถึงเดิม ส่วนผลลัพธ์ประเภทการตั้งค่าจะเพียงเลื่อนไปและโฟกัสตัวควบคุมโดยไม่เปลี่ยนค่าอัตโนมัติ รายการที่ยังใช้ไม่ได้จะแสดงเหตุผล และ `Esc` จะปิดการค้นหาแล้วคืนโฟกัสเดิม

## ตัวอย่างหน้าจอ

<p align="center">
  <img src="assets/interface-overview-2026-04.png" alt="หน้าจอ KG-next" width="100%" />
</p>

กราฟหลักและภาพรวมด่วนแสดงข้อมูลต่อไปนี้:

<p align="center">
  <img src="assets/winrate-quick-overview-2026-04.png" alt="กราฟอัตราชนะและภาพรวมด่วนของ KG-next" width="46%" />
</p>

- เส้นสีน้ำเงิน / สีม่วง: แนวโน้มอัตราชนะของทั้งสองฝ่าย
- เส้นสีเขียว: การเปลี่ยนแปลงของคะแนนนำ
- แถบ heatmap ด้านล่าง: ตำแหน่งที่มีความผิดพลาดใหญ่ตลอดทั้งเกม
- เส้นแนวตั้ง: ตำแหน่งหมากปัจจุบันหรือหมากที่ชี้อยู่

## แตกต่างจาก lizzieyzy เดิมอย่างไร

| หัวข้อเปรียบเทียบ | `lizzieyzy` เดิม | `KG-next` |
| --- | --- | --- |
| สถานะปัจจุบัน | โปรเจกต์เดิมที่ผู้ใช้จำนวนมากยังจำได้ แต่ไม่มีการดูแลต่อเนื่องในทางปฏิบัติ | สาขาที่ดูแลอยู่ในปัจจุบัน เน้นการใช้งานและการเผยแพร่ |
| การดึงเกม Fox | ขั้นตอนเดิมใช้งานไม่ได้ในหลายกรณี | กู้คืนขั้นตอนที่ใช้บ่อยและรองรับการใส่ชื่อเล่น |
| วิธีกรอกข้อมูล | มักต้องรู้หมายเลขบัญชีก่อน | ใส่ชื่อเล่น Fox แล้วโปรแกรมจับคู่บัญชีให้ |
| การตั้งค่า KataGo | มักต้องเตรียมสภาพแวดล้อมและทรัพยากรเอง | แพ็กเกจแนะนำมาพร้อม KataGo และโมเดลเริ่มต้น |
| การเลือกดาวน์โหลดบน Windows | ผู้ใช้ต้องตัดสินใจเองหลายอย่าง | แยกแพ็กเกจ portable ตามฮาร์ดแวร์อย่างชัดเจน |
| การซิงก์กระดาน | มักต้องประกอบสภาพแวดล้อมเอง | แพ็กเกจหลักของ Windows มี `readboard.exe` แบบเนทีฟ |

## การเปิดครั้งแรกบน macOS

เลือกแพ็กเกจที่ตรงกับ Mac ของคุณ เปิด DMG แล้วลาก `KG-next` ไปยัง Applications จากนั้นนำดิสก์ติดตั้งออกและเปิดโปรแกรมจากโฟลเดอร์ Applications ใน Finder รุ่นที่เผยแพร่ของ KG-next ไม่ได้ลงนามด้วย Apple Developer ID และไม่ได้ผ่าน notarization macOS จึงอาจปิดกั้นการเปิดครั้งแรก ให้ทำตาม [คู่มือติดตั้ง](docs/INSTALL.md) เพื่อเปิดโปรแกรม

## เอกสารและการมีส่วนร่วม

- [ขอความช่วยเหลือ](SUPPORT.md)
- [คู่มือติดตั้ง](docs/INSTALL.md)
- [รายละเอียดแพ็กเกจ](docs/PACKAGES.md)
- [คำถามที่พบบ่อยและการแก้ปัญหา](docs/TROUBLESHOOTING.md)
- [แพลตฟอร์มที่ทดสอบแล้ว](docs/TESTED_PLATFORMS.md)
- [GitHub Releases](https://github.com/22nsuk/KG-next/releases)
- [GitHub Issues](https://github.com/22nsuk/KG-next/issues)
- [แผนงานโครงการ](ROADMAP.md)
- [ร่วมพัฒนา](CONTRIBUTING.md)
- [บันทึกการเปลี่ยนแปลง](CHANGELOG.md)

## เครดิต

- โปรเจกต์ดั้งเดิม: [yzyray/lizzieyzy](https://github.com/yzyray/lizzieyzy)
- KataGo: [lightvector/KataGo](https://github.com/lightvector/KataGo)
- เครื่องมือซิงก์กระดาน: [qiyi71w/readboard](https://github.com/qiyi71w/readboard)

ขอบคุณ [qiyi71w](https://github.com/qiyi71w) ที่ดูแลและปรับปรุง readboard อย่างต่อเนื่อง

ขอบคุณผู้ร่วมพัฒนาทุกคน:

<p align="left">
  <a href="https://github.com/22nsuk/KG-next/graphs/contributors">
    <img src="https://contrib.rocks/image?repo=22nsuk/KG-next" alt="ผู้ร่วมพัฒนา KG-next" />
  </a>
</p>

ข้อมูลอ้างอิงการดึงเกม Fox:

- [yzyray/FoxRequest](https://github.com/yzyray/FoxRequest)
- [FuckUbuntu/Lizzieyzy-Helper](https://github.com/FuckUbuntu/Lizzieyzy-Helper)

## การแปล

ยินดีรับ Pull Request สำหรับการแปล README นี้ Translations are welcome; please submit a Pull Request.
