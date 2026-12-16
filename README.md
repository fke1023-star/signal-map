# 信号地图 Signal Map

众包的运营商信号地图（安卓）。大家边走边测，手机把 4G/5G 信号上传到云端，按约 100 米方格汇总，在 Google 地图上用颜色显示每家运营商的覆盖和质量。

## 功能

- **测量**：点“开始测量”后在后台运行（通知栏可停止），每 5 秒 / 每走 20 米记录一次。双卡手机两张卡的运营商都会测。
- **指标**：RSRP、RSRQ、SINR；区分 4G（LTE）和 5G（NR），5G NSA 下的 NR 信号也会记录。
- **地图**：Google 地图上画 100 米方格，可切换
  - 运营商（自动列出数据里出现过的所有运营商）
  - 4G+5G（取较强者）/ 只看 4G / 只看 5G
  - 覆盖（按 RSRP 着色）/ 质量（按 SINR 着色）
  - 点一下方格，显示平均值和样本数
- **颜色**（绿 → 红）

  | 等级 | RSRP (dBm) | SINR (dB) |
  |---|---|---|
  | 很好 | ≥ -80 | ≥ 20 |
  | 好 | -80 … -90 | 13 … 20 |
  | 一般 | -90 … -100 | 5 … 13 |
  | 差 | -100 … -110 | 0 … 5 |
  | 很差 | < -110 | < 0 |

- **隐私**：只上传方格坐标和信号值，不上传精确位置、轨迹、用户或设备标识。APP 只能读汇总结果，读不到单条记录。汇总只取最近 90 天的数据。

要求：安卓 10 及以上。苹果手机不开放信号强度接口，所以没有 iOS 版。

## 上线步骤（大约 20 分钟）

### 1. 建 Supabase 后台（免费）
1. 到 supabase.com 注册，新建一个项目（Region 选 Frankfurt 离巴尔干最近）。
2. 左侧 **SQL Editor** → 粘贴 `supabase/schema.sql` 全部内容 → **Run**。
3. **Project Settings → API**，记下 **Project URL** 和 **anon public** 密钥。

### 2. 申请 Google 地图密钥
1. 打开 console.cloud.google.com，新建项目。
2. **APIs & Services → Library**，启用 **Maps SDK for Android**（安卓地图 SDK 不按次收费，但需要绑定结算账户）。
3. **Credentials → Create credentials → API key**。建议在密钥限制里选 “Android apps”，填包名 `app.signalmap`。

### 3. 编译 APK

**方式 A：GitHub 云端编译（不用装任何软件）**
1. 新建一个 GitHub 仓库，把这个文件夹全部上传。
2. 仓库 **Settings → Secrets and variables → Actions**，添加三个 secret：
   `SUPABASE_URL`、`SUPABASE_ANON_KEY`、`MAPS_API_KEY`。
3. **Actions** 页面运行 “Build APK”，完成后在该次运行的 Artifacts 里下载 `SignalMap-apk`，解压得到 `app-debug.apk`。

**方式 B：Android Studio**
1. 用 Android Studio 打开这个文件夹。
2. 在根目录的 `local.properties` 里加三行：
   ```
   SUPABASE_URL=https://xxxx.supabase.co
   SUPABASE_ANON_KEY=eyJ...
   MAPS_API_KEY=AIza...
   ```
3. Run ▶ 装到手机上。

### 4. 安装
把 APK 发到安卓手机上打开安装（需要允许“安装未知来源应用”）。第一次打开允许位置、电话、通知权限。

## 文件结构

```
supabase/schema.sql          数据库表、权限、汇总视图
app/src/main/java/app/signalmap/
  SignalReader.kt            读取每张 SIM 的 LTE / NR 信号
  RecorderService.kt         后台测量 + 批量上传
  SupabaseApi.kt             上传 / 读取汇总数据
  MainActivity.kt            地图、筛选、图例
  SignalColors.kt            颜色分级门限
  Grid.kt                    100 米方格
.github/workflows/build.yml  GitHub 自动编译
```

## 已知限制 / 后续可做

- 匿名就能上传，理论上有人可以刷假数据。用户多了以后可以加 Supabase 匿名登录 + 频率限制。
- 方格固定 100 米。地图缩得很小时不显示方格（太多了），后面可以加 500 米 / 1 公里的汇总层。
- 上传失败的数据只保存在内存里，APP 被杀掉会丢；可以改成存本地数据库。
- 发布到 Google Play 需要写隐私政策，并说明后台使用位置的理由。
