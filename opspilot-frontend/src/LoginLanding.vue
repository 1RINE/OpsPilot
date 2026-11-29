<script setup lang="ts">
import { onMounted } from 'vue'
import { Activity, Check, ChevronDown, Fingerprint, GitBranch, ShieldCheck, Sparkles, Terminal, Workflow } from 'lucide-vue-next'

function focusLogin(event: MouseEvent) {
  // Pointer users keep their mobile keyboard closed until they choose a field.
  if (event.detail === 0) {
    requestAnimationFrame(() => document.getElementById('login-username')?.focus({ preventScroll: true }))
  }
}

onMounted(() => {
  const id = window.location.hash.slice(1)
  if (['login', 'workflow', 'control', 'landing-home'].includes(id)) {
    requestAnimationFrame(() => document.getElementById(id)?.scrollIntoView({ behavior: 'instant' }))
  }
})
</script>

<template>
  <div id="landing-home" class="landing">
    <a class="landing-skip" href="#login" @click="focusLogin">跳至登录</a>
    <header class="landing-nav">
      <div class="landing-nav-inner">
        <a class="landing-logo" href="#landing-home" aria-label="OpsPilot 首页">
          <span class="landing-logo-mark" aria-hidden="true"><Terminal :size="18" :stroke-width="2.3" /></span>
          OpsPilot
        </a>
        <span class="landing-nav-divider" aria-hidden="true"></span>
        <nav aria-label="首页导航">
          <a href="#workflow">工作方式</a>
          <a href="#control">安全与控制</a>
        </nav>
        <a class="landing-nav-login" href="#login" @click="focusLogin">登录工作台</a>
      </div>
    </header>

    <main>
      <section class="landing-hero" aria-labelledby="landing-title">
        <div class="hero-orbit" aria-hidden="true"></div>
        <div class="landing-container">
          <div class="hero-copy">
            <span class="landing-eyebrow"><span></span> YOUR INFRASTRUCTURE. YOUR CONTROL.</span>
            <h1 id="landing-title">从发现问题，<br />到<span>掌控全局。</span></h1>
            <p>连接主机，让 AI 协助诊断。<br class="mobile-break" />每一步执行，由你决定。</p>
            <div class="hero-actions">
              <a class="landing-cta" href="#login" @click="focusLogin">进入 OpsPilot</a>
              <a class="landing-secondary" href="#workflow">看看它如何工作 <ChevronDown :size="17" /></a>
            </div>
            <div class="hero-capabilities"><span><Terminal :size="15" /> SSH 终端</span><span><Sparkles :size="15" /> AI 诊断</span><span><ShieldCheck :size="15" /> 人工审批</span></div>
          </div>

          <div class="hero-console" aria-label="OpsPilot 工作台界面示意">
            <div class="console-chrome"><div class="window-dots"><i></i><i></i><i></i></div><span><Terminal :size="13" /> OpsPilot / workspace</span><span class="demo-tag">界面示意</span></div>
            <div class="console-layout">
              <aside class="demo-hosts"><span class="demo-label">基础设施</span><div class="demo-host selected"><span class="host-light"></span> production-web <span>SSH</span></div><div class="demo-host"><span class="host-light muted"></span> staging-api</div><div class="demo-host"><span class="host-light muted"></span> data-worker</div><div class="demo-host-foot"><Fingerprint :size="15" /> 主机指纹已核对</div></aside>
              <div class="demo-terminal"><div class="demo-tab"><Terminal :size="14" /> production-web <span>bash</span></div><div class="terminal-lines"><p class="terminal-comment"># 先看清现场，再决定下一步</p><p><span class="terminal-prompt">ops@production ~ $</span> systemctl status nginx</p><p class="terminal-green">● nginx.service — A high performance web server</p><p class="terminal-indent">Active: active (running)</p><p class="terminal-indent">Memory: 24.8M</p><p><span class="terminal-prompt">ops@production ~ $</span> <span class="terminal-cursor"></span></p></div><div class="terminal-metrics"><span><Activity :size="14" /> CPU <b>12%</b></span><span>内存 <b>1.2 / 4 GB</b></span><span>磁盘 <b>38%</b></span></div></div>
              <aside class="demo-agent"><div class="demo-agent-heading"><Sparkles :size="15" /> Agent 协作</div><p>检查 Nginx 服务状态</p><div class="demo-agent-event"><Check :size="15" /><span>服务状态已采集<small>诊断记录已保存</small></span></div><div class="demo-approval"><span><ShieldCheck :size="14" /> 等待你的确认</span><p>检查最近的错误日志</p><code>tail -n 50 /var/log/nginx/error.log</code><div>审批后执行</div></div><span class="demo-agent-note">AI 提出建议，你保留控制权。</span></aside>
            </div>
          </div>
          <div class="hero-bottom"><span>BUILT FOR THE WAY YOU OPERATE</span><a href="#workflow" aria-label="向下了解工作方式"><ChevronDown :size="21" /></a></div>
        </div>
      </section>

      <section id="workflow" class="landing-workflow" aria-labelledby="workflow-title">
        <div class="section-intro"><span class="landing-eyebrow">ONE CONNECTED WORKFLOW</span><h2 id="workflow-title">少一点窗口切换。<br /><span>多一点从容。</span></h2><p>终端、诊断、审批和文件，<br />在同一个工作台里衔接。</p></div>
        <div class="workflow-track">
          <article><span class="workflow-node"><Terminal :size="23" /></span><div><h3>连接，像你习惯的那样。</h3><p>选中主机，打开 SSH 终端。保留熟悉的命令行，也保留重新连接后的会话上下文。</p><div class="workflow-code"><span>~ $</span> ssh production-web <span class="code-check"><Check :size="16" /> 已连接</span></div></div></article>
          <article><span class="workflow-node violet"><Sparkles :size="23" /></span><div><h3>让诊断有据可循。</h3><p>让 Agent 根据现场信息继续分析。工具调用、执行结果与诊断过程，都有记录可查。</p><div class="workflow-chips"><span>采集现场</span><i>·</i><span>分析结果</span><i>·</i><span>提出下一步</span></div></div></article>
          <article><span class="workflow-node green"><GitBranch :size="23" /></span><div><h3>审阅之后，再向前一步。</h3><p>检查命令，审阅文件差异，再决定是否执行。让每一次变更都有清楚的来由。</p><div class="workflow-diff"><code><span>−</span> worker_connections 512;</code><code><span>+</span> worker_connections 1024;</code><small>文件差异示意</small></div></div></article>
        </div>
      </section>

      <section id="control" class="landing-control" aria-labelledby="control-title">
        <div class="landing-container">
          <div class="control-symbol" aria-hidden="true"><ShieldCheck :size="40" /></div>
          <span class="landing-eyebrow">HUMAN IN THE LOOP</span>
          <h2 id="control-title">AI 参与。<br /><span>决定权始终在你。</span></h2>
          <p>从主机身份校验，到执行前的人工审批，<br />把控制留在每个重要的节点。</p>
          <div class="control-principles"><span><Fingerprint :size="17" /> 主机指纹校验</span><span><ShieldCheck :size="17" /> 工具执行审批</span><span><Workflow :size="17" /> 过程记录与恢复</span></div>
        </div>
      </section>

      <section class="landing-login" aria-labelledby="login-heading">
        <div class="login-invitation"><span class="landing-eyebrow">READY WHEN YOU ARE</span><h2 id="login-heading">你的下一次排障，<br /><span>从这里开始。</span></h2><p>登录 OpsPilot，回到你的主机与会话。</p><div class="login-invitation-mark" aria-hidden="true"><Terminal :size="44" /><span>OpsPilot</span><i>_</i></div></div>
        <slot />
      </section>
    </main>
    <footer class="landing-footer">
      <a class="landing-logo" href="#landing-home">
        <span class="landing-logo-mark" aria-hidden="true"><Terminal :size="16" :stroke-width="2.2" /></span>
        OpsPilot
      </a>
      <span>保持连接，保持掌控。</span>
      <a href="#landing-home">回到顶部</a>
    </footer>
  </div>
</template>
