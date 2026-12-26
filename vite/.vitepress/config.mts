import { defineConfig } from 'vitepress'

export default defineConfig({
  title: 'MiPay HCE',
  cleanUrls: true,
  lastUpdated: false,

  themeConfig: {
    search: {
      provider: 'local'
    },
    socialLinks: [
      { icon: 'github', link: 'https://github.com/AkinaHaruka/MiPayHCE' }
    ]
  },

  locales: {
    root: {
      label: '简体中文',
      lang: 'zh-CN',
      description: '基于 libxposed API 102 的小米 MiPay HCE 卡面注入与扩展平台模块',
      themeConfig: {
        nav: [
          { text: '首页', link: '/' },
          { text: '用户手册', link: '/user/getting-started' },
          { text: '开发者手册', link: '/dev/overview' }
        ],
        sidebar: [
          {
            text: '用户手册',
            items: [
              { text: '快速开始', link: '/user/getting-started' }
            ]
          },
          {
            text: '开发者手册',
            items: [
              { text: '总则', link: '/dev/overview' },
              { text: '扩展协议 (v2)', link: '/dev/enhance-protocol' },
              { text: 'MiPayHCEKit (v1)', link: '/dev/mipayhce-kit' },
              { text: '技术说明与构建', link: '/dev/technical-notes' },
              { text: 'Hook 参考', link: '/dev/hook-reference' },
              { text: '系统适配器接入指南', link: '/dev/adapter-guide' }
            ]
          }
        ],
        outline: {
          label: '页面导航'
        },
        docFooter: {
          prev: '上一页',
          next: '下一页'
        },
        returnToTopLabel: '回到顶部',
        sidebarMenuLabel: '菜单',
        darkModeSwitchLabel: '主题'
      }
    },
    en: {
      label: 'English',
      lang: 'en-US',
      link: '/en/',
      description: 'An LSPosed module for injecting Android HCE services into Xiaomi MiPay',
      themeConfig: {
        nav: [
          { text: 'Home', link: '/en/' },
          { text: 'User Guide', link: '/en/user/getting-started' },
          { text: 'Developer Guide', link: '/en/dev/overview' }
        ],
        sidebar: [
          {
            text: 'User Guide',
            items: [
              { text: 'Getting Started', link: '/en/user/getting-started' }
            ]
          },
          {
            text: 'Developer Guide',
            items: [
              { text: 'Overview', link: '/en/dev/overview' },
              { text: 'Enhance Protocol (v2)', link: '/en/dev/enhance-protocol' },
              { text: 'MiPayHCEKit (v1)', link: '/en/dev/mipayhce-kit' },
              { text: 'Technical Notes & Building', link: '/en/dev/technical-notes' },
              { text: 'Hook Reference', link: '/en/dev/hook-reference' },
              { text: 'System Adapter Guide', link: '/en/dev/adapter-guide' }
            ]
          }
        ]
      }
    }
  }
})
