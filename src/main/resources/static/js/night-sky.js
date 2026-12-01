/*
 * night-sky.js — 主题氛围特效（Canvas）
 *
 * 暗色模式：150 颗闪烁星星 + 少数十字光星 + 星座若隐若现连线（北斗七星 / 仙后座 W）
 * 浅色模式：「流动晨光」——大尺度环境色域缓慢漂移（Stripe/Vercel ambient gradient 风格）
 *           + 2 道融入色域的光束亮脊 + 30 个带光晕的漂浮微粒（进束提亮）
 * 流星（暗/浅色通用）：右上角出现、向左下划过（单一方向），浅色下为暖金色尾迹
 *
 * fixed 全屏 canvas（z-index 0），位于毛玻璃纹理层之上、内容区(z1)之下，
 * 不拦截任何点击。frame() 每帧按 data-theme 分支渲染，切主题即时生效；
 * 切 Tab 暂停省 CPU；prefers-reduced-motion 时画静态版本。
 */
(function () {
    'use strict';

    var STAR_COUNT = 150;          // 暗色：常驻星星数
    var METEOR_MIN_GAP = 1600;     // 流星最小间隔 ms（暗/浅色通用）
    var METEOR_MAX_GAP = 4200;     // 流星最大间隔 ms
    var PARTICLE_COUNT = 30;       // 浅色：微粒数

    var canvas = null;
    var ctx = null;
    var rafId = 0;
    var stars = [];
    var meteors = [];
    var nextMeteorAt = 0;
    var particles = [];
    var beams = [];
    var blobs = [];
    var running = false;
    var reducedMotion = false;

    function isDark() {
        return document.documentElement.getAttribute('data-theme') === 'dark';
    }

    function reducedMotionPreferred() {
        return window.matchMedia('(prefers-reduced-motion: reduce)').matches;
    }

    function rand(min, max) {
        return min + Math.random() * (max - min);
    }

    /* ==================== 暗色：星空 ==================== */

    function makeStar(w, h) {
        var period = rand(6000, 20000);   // 生灭周期：每颗星独立随机
        return {
            x: Math.random() * w,
            y: Math.random() * h,
            r: rand(0.5, 1.9),
            baseA: rand(0.45, 1.0),
            twSpeed: rand(0.0004, 0.0016),
            twPhase: Math.random() * Math.PI * 2,
            spark: Math.random() < 0.08,
            cycSpeed: 1 / period,
            cycPhase: Math.random(),      // 生灭相位错开：这里暗了别处亮
            onFrac: rand(0.5, 1.0),       // 周期内可见占比：1.0 = 永不消失，越小消失越频繁
            ramp: rand(0.06, 0.14)        // 淡入/淡出占周期的比例
        };
    }

    // 生灭包络：0（完全消失）~ 1（完全可见），边缘 smoothstep 淡入淡出
    function starLife(s, now) {
        if (s.onFrac >= 1) return 1;
        var t = (now * s.cycSpeed + s.cycPhase) % 1;
        if (t >= s.onFrac) return 0;
        var d = Math.min(t, s.onFrac - t) / s.ramp;
        if (d >= 1) return 1;
        return d * d * (3 - 2 * d);
    }

    function drawStars(now) {
        for (var i = 0; i < stars.length; i++) {
            var s = stars[i];
            var life = reducedMotion ? 1 : starLife(s, now);
            if (life <= 0) continue; // 真消失：这帧不画
            // 深幅随机闪烁：低谷接近熄灭，相位/速度各自随机 → 邻星明暗交替
            var tw = reducedMotion ? 1 : 0.55 + 0.45 * Math.sin(s.twPhase + now * s.twSpeed);
            var a = s.baseA * life * tw;
            ctx.globalAlpha = a;
            ctx.fillStyle = '#ffffff';
            ctx.beginPath();
            ctx.arc(s.x, s.y, s.r, 0, Math.PI * 2);
            ctx.fill();
            if (s.spark) {
                ctx.globalAlpha = a * 0.55;
                ctx.strokeStyle = '#ffffff';
                ctx.lineWidth = 0.6;
                ctx.beginPath();
                ctx.moveTo(s.x - s.r * 3.4, s.y);
                ctx.lineTo(s.x + s.r * 3.4, s.y);
                ctx.moveTo(s.x, s.y - s.r * 3.4);
                ctx.lineTo(s.x, s.y + s.r * 3.4);
                ctx.stroke();
            }
        }
        ctx.globalAlpha = 1;
    }

    function makeMeteor(w, h) {
        // 统一从右上角区域出现，向左下方划过（单一固定方向）
        return {
            x: rand(w * 0.55, w * 1.08),
            y: rand(-50, h * 0.22),
            vx: -rand(6, 9),
            vy: rand(3.4, 5.2),
            len: rand(110, 200),
            life: 1,
            decay: rand(0.006, 0.013)
        };
    }

    function drawMeteors(onLight) {
        // 浅色背景上白流星看不见，改用暖金尾迹；暗色保持白色+淡蓝尾迹
        var headC = onLight ? 'rgba(255,158,44,' : 'rgba(255,255,255,';
        var tailC = onLight ? 'rgba(255,150,90,' : 'rgba(147,197,253,';
        var headDot = onLight ? '#ff9e2c' : '#ffffff';
        for (var i = meteors.length - 1; i >= 0; i--) {
            var m = meteors[i];
            m.x += m.vx;
            m.y += m.vy;
            m.life -= m.decay;
            if (m.life <= 0 || m.y > window.innerHeight + 40 || m.x < -m.len - 60) {
                meteors.splice(i, 1);
                continue;
            }
            var nx = m.vx, ny = m.vy;
            var norm = Math.sqrt(nx * nx + ny * ny);
            nx /= norm; ny /= norm;
            var tx = m.x - nx * m.len, ty = m.y - ny * m.len;
            var grad = ctx.createLinearGradient(m.x, m.y, tx, ty);
            grad.addColorStop(0, headC + (1.0 * m.life) + ')');
            grad.addColorStop(0.35, tailC + (0.68 * m.life) + ')');
            grad.addColorStop(1, tailC + '0)');
            ctx.strokeStyle = grad;
            ctx.lineWidth = 2.6;
            ctx.lineCap = 'round';
            ctx.beginPath();
            ctx.moveTo(m.x, m.y);
            ctx.lineTo(tx, ty);
            ctx.stroke();
            ctx.globalAlpha = m.life;
            ctx.fillStyle = headDot;
            ctx.beginPath();
            ctx.arc(m.x, m.y, 2.4, 0, Math.PI * 2);
            ctx.fill();
            ctx.globalAlpha = 1;
        }
    }

    /* ==================== 暗色：星座（若隐若现连线） ==================== */

    // 两组星图（归一化坐标，随窗口缩放）：北斗七星（右上，勺形）+ 仙后座 W（左下）。
    // 连线透明度缓慢淡入淡出（各边相位错开，约一半周期不可见）→ 若隐若现。
    var CONSTELLATIONS = [
        {
            pts: [[0.50, 0.34], [0.57, 0.28], [0.64, 0.23], [0.73, 0.19], [0.80, 0.25], [0.77, 0.34], [0.68, 0.32]],
            edges: [[0, 1], [1, 2], [2, 3], [3, 4], [4, 5], [5, 6], [6, 3]],
            nodeR: 2.2, lineA: 0.20
        },
        {
            pts: [[0.10, 0.68], [0.16, 0.74], [0.22, 0.66], [0.28, 0.75], [0.34, 0.67]],
            edges: [[0, 1], [1, 2], [2, 3], [3, 4]],
            nodeR: 1.7, lineA: 0.13
        }
    ];

    function drawConstellations(now) {
        var w = window.innerWidth, h = window.innerHeight;
        for (var c = 0; c < CONSTELLATIONS.length; c++) {
            var cs = CONSTELLATIONS[c];
            var pts = [];
            for (var i = 0; i < cs.pts.length; i++) {
                pts.push({ x: cs.pts[i][0] * w, y: cs.pts[i][1] * h });
            }
            // 连线：若隐若现——每条线独立呼吸，负半周期完全隐去
            for (var e = 0; e < cs.edges.length; e++) {
                var la = Math.sin(now * 0.00045 + e * 1.3 + c * 2.4);
                if (la <= 0) continue;
                var a = pts[cs.edges[e][0]], b = pts[cs.edges[e][1]];
                ctx.strokeStyle = 'rgba(255,255,255,' + (cs.lineA * la).toFixed(3) + ')';
                ctx.lineWidth = 0.8;
                ctx.beginPath();
                ctx.moveTo(a.x, a.y);
                ctx.lineTo(b.x, b.y);
                ctx.stroke();
            }
            // 节点星：更亮 + 光晕 + 十字光芒，闪烁与普通星一致
            for (var n = 0; n < pts.length; n++) {
                var p = pts[n];
                var tw = reducedMotion ? 1 : 0.72 + 0.28 * Math.sin(now * 0.0012 + n * 1.7 + c * 3);
                ctx.fillStyle = '#ffffff';
                // 柔光晕
                ctx.globalAlpha = 0.20 * tw;
                ctx.beginPath();
                ctx.arc(p.x, p.y, cs.nodeR * 2.6, 0, Math.PI * 2);
                ctx.fill();
                // 星体
                ctx.globalAlpha = 0.95 * tw;
                ctx.beginPath();
                ctx.arc(p.x, p.y, cs.nodeR, 0, Math.PI * 2);
                ctx.fill();
                // 细十字光芒
                ctx.globalAlpha = 0.35 * tw;
                ctx.strokeStyle = '#ffffff';
                ctx.lineWidth = 0.6;
                ctx.beginPath();
                ctx.moveTo(p.x - cs.nodeR * 3, p.y);
                ctx.lineTo(p.x + cs.nodeR * 3, p.y);
                ctx.moveTo(p.x, p.y - cs.nodeR * 3);
                ctx.lineTo(p.x, p.y + cs.nodeR * 3);
                ctx.stroke();
            }
            ctx.globalAlpha = 1;
        }
    }

    /* ==================== 浅色：流动晨光 ==================== */

    // 环境色域：4 团大尺度柔光，利萨茹轨迹缓慢漂移 + 半径呼吸
    function buildBlobs(w, h) {
        var R = Math.hypot(w, h);
        blobs = [
            { bx: 0.18, by: 0.22, r: 0.55, a: 0.30, color: '110,150,255',
              ax: 0.14, ay: 0.10, sp: 1 / 43000, ph: 0.0 },     // 淡蓝（主）
            { bx: 0.72, by: 0.14, r: 0.48, a: 0.24, color: '168,140,255',
              ax: 0.11, ay: 0.09, sp: 1 / 56000, ph: 2.1 },     // 淡紫
            { bx: 0.50, by: 0.68, r: 0.52, a: 0.22, color: '255,198,118',
              ax: 0.13, ay: 0.11, sp: 1 / 61000, ph: 4.0 },     // 淡金
            { bx: 0.88, by: 0.55, r: 0.40, a: 0.20, color: '120,200,255',
              ax: 0.09, ay: 0.12, sp: 1 / 49000, ph: 5.2 }      // 青蓝
        ];
        for (var i = 0; i < blobs.length; i++) {
            blobs[i].R = R;
        }
    }

    // 光束：融入色域的"亮脊"，颜色与色域同系
    function buildBeams(w, h) {
        var len = Math.hypot(w, h) * 1.4;
        beams = [
            {
                ox: w * 0.18, oy: -60,
                dx: 0.38, dy: 0.925,
                width: Math.max(140, w * 0.11),
                len: len,
                peakA: 0.18,
                color: '130,165,255',
                phase: 0,
                breathMs: 13000
            },
            {
                ox: w * 0.58, oy: -100,
                dx: 0.52, dy: 0.854,
                width: Math.max(90, w * 0.07),
                len: len,
                peakA: 0.14,
                color: '255,205,140',
                phase: 3.1,
                breathMs: 10500
            }
        ];
    }

    function makeParticle(w, h) {
        var blue = Math.random() < 0.6;
        return {
            x: Math.random() * w,
            y: Math.random() * h,
            r: rand(1.3, 3.0),
            baseA: rand(0.30, 0.60),
            vy: rand(0.10, 0.34),
            swayAmp: rand(8, 26),
            swaySpeed: rand(0.0004, 0.001),
            swayPhase: Math.random() * Math.PI * 2,
            color: blue ? '110,150,255' : '255,180,100'
        };
    }

    function drawLightScene(now) {
        var w = window.innerWidth, h = window.innerHeight;

        // ---- 环境色域（缓慢漂移 + 呼吸）----
        for (var b = 0; b < blobs.length; b++) {
            var bl = blobs[b];
            var move = reducedMotion ? 0 : 1;
            var cx = bl.bx * w + Math.sin(now * bl.sp * Math.PI * 2 + bl.ph) * bl.ax * w * move;
            var cy = bl.by * h + Math.cos(now * bl.sp * Math.PI * 2 + bl.ph * 1.7) * bl.ay * h * move;
            var rBreathe = reducedMotion ? 1
                : 0.85 + 0.15 * Math.sin(now * bl.sp * Math.PI * 2 + bl.ph * 2.3);
            var r = bl.r * bl.R * rBreathe;
            var g = ctx.createRadialGradient(cx, cy, 0, cx, cy, r);
            g.addColorStop(0, 'rgba(' + bl.color + ',' + bl.a + ')');
            g.addColorStop(1, 'rgba(' + bl.color + ',0)');
            ctx.fillStyle = g;
            ctx.fillRect(0, 0, w, h);
        }

        // ---- 光束亮脊（呼吸式明暗）----
        for (var i = 0; i < beams.length; i++) {
            var bm = beams[i];
            var breath = reducedMotion ? 1
                : 0.78 + 0.22 * Math.sin(now * (Math.PI * 2 / bm.breathMs) + bm.phase);
            var peak = bm.peakA * breath;
            var ang = Math.atan2(bm.dy, bm.dx);
            ctx.save();
            ctx.translate(bm.ox, bm.oy);
            ctx.rotate(ang - Math.PI / 2);
            var lg = ctx.createLinearGradient(-bm.width / 2, 0, bm.width / 2, 0);
            lg.addColorStop(0, 'rgba(' + bm.color + ',0)');
            lg.addColorStop(0.5, 'rgba(' + bm.color + ',' + peak + ')');
            lg.addColorStop(1, 'rgba(' + bm.color + ',0)');
            ctx.fillStyle = lg;
            ctx.fillRect(-bm.width / 2, 0, bm.width, bm.len);
            ctx.restore();
        }

        // ---- 微粒：光晕 + 核心，进束提亮 ----
        for (var p = 0; p < particles.length; p++) {
            var pt = particles[p];
            var dx;
            if (!reducedMotion) {
                pt.y -= pt.vy;
                if (pt.y < -20) { pt.y = h + 20; pt.x = Math.random() * w; }
                dx = pt.x + Math.sin(pt.swayPhase + now * pt.swaySpeed) * pt.swayAmp;
                if (dx < -40) dx += w + 80; else if (dx > w + 40) dx -= w + 80;
            } else {
                dx = pt.x;
            }

            var inBeam = 0;
            for (var j = 0; j < beams.length; j++) {
                var bm2 = beams[j];
                var vx = dx - bm2.ox, vy = pt.y - bm2.oy;
                var cross = Math.abs(vx * bm2.dy - vy * bm2.dx);
                if (cross < bm2.width * 0.45) {
                    inBeam = Math.max(inBeam, 1 - cross / (bm2.width * 0.45));
                }
            }
            var alpha = pt.baseA * (1 + inBeam * 1.8);
            if (alpha > 0.9) alpha = 0.9;
            var color = inBeam > 0.35 ? '255,240,210' : pt.color;

            // 光晕
            ctx.globalAlpha = alpha * 0.30;
            ctx.fillStyle = 'rgba(' + color + ',1)';
            ctx.beginPath();
            ctx.arc(dx, pt.y, pt.r * 3.2, 0, Math.PI * 2);
            ctx.fill();
            // 核心
            ctx.globalAlpha = alpha;
            ctx.beginPath();
            ctx.arc(dx, pt.y, pt.r * (1 + inBeam * 0.5), 0, Math.PI * 2);
            ctx.fill();
        }
        ctx.globalAlpha = 1;
    }

    /* ==================== 生命周期 ==================== */

    function resize() {
        if (!canvas) return;
        var dpr = Math.min(window.devicePixelRatio || 1, 2);
        canvas.width = Math.floor(window.innerWidth * dpr);
        canvas.height = Math.floor(window.innerHeight * dpr);
        canvas.style.width = window.innerWidth + 'px';
        canvas.style.height = window.innerHeight + 'px';
        ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
        var w = window.innerWidth, h = window.innerHeight;
        stars = [];
        for (var i = 0; i < STAR_COUNT; i++) stars.push(makeStar(w, h));
        buildBlobs(w, h);
        buildBeams(w, h);
    }

    function frame(now) {
        if (!running) return;
        ctx.clearRect(0, 0, window.innerWidth, window.innerHeight);
        var dark = isDark();
        if (dark) {
            drawStars(now);
            drawConstellations(now);
        } else {
            drawLightScene(now);
        }
        // 流星：暗/浅色通用（浅色为暖金色尾迹），右上角出现、单一方向
        if (!reducedMotion) {
            if (now >= nextMeteorAt) {
                meteors.push(makeMeteor(window.innerWidth, window.innerHeight));
                nextMeteorAt = now + rand(METEOR_MIN_GAP, METEOR_MAX_GAP);
            }
            drawMeteors(!dark);
        }
        rafId = requestAnimationFrame(frame);
    }

    function start() {
        if (running || !canvas) return;
        running = true;
        resize();
        nextMeteorAt = performance.now() + rand(1200, METEOR_MAX_GAP);
        rafId = requestAnimationFrame(frame);
    }

    function init() {
        if (document.getElementById('night-sky')) return;
        reducedMotion = reducedMotionPreferred();

        canvas = document.createElement('canvas');
        canvas.id = 'night-sky';
        canvas.setAttribute('aria-hidden', 'true');
        document.body.appendChild(canvas);
        ctx = canvas.getContext('2d');

        var w = window.innerWidth, h = window.innerHeight;
        for (var i = 0; i < PARTICLE_COUNT; i++) particles.push(makeParticle(w, h));

        window.addEventListener('resize', function () {
            if (running) resize();
        });

        document.addEventListener('visibilitychange', function () {
            if (document.hidden) {
                if (rafId) { cancelAnimationFrame(rafId); rafId = 0; }
            } else if (running) {
                rafId = requestAnimationFrame(frame);
            }
        });

        // 主题切换无需监听：frame() 每帧按 data-theme 分支渲染，切换即时生效

        window.matchMedia('(prefers-reduced-motion: reduce)').addEventListener('change', function (e) {
            reducedMotion = e.matches;
        });

        start();
    }

    if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', init);
    } else {
        init();
    }
})();
