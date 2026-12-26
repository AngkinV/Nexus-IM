const root = document.documentElement
const theme = document.querySelector('.appearance select')
const themeIcon = document.querySelector('.appearance use')
const preference = 'nexus-site-theme'

function applyTheme() {
  root.dataset.theme = theme.value
  root.style.colorScheme = theme.value === 'system' ? 'light dark' : theme.value
  themeIcon.setAttribute('href', '#' + theme.value)
  theme.parentElement.title = '外观主题 · ' + theme.selectedOptions[0].label
}

try {
  const savedTheme = localStorage.getItem(preference)
  if (['light', 'dark'].includes(savedTheme)) theme.value = savedTheme
} catch {
  // Private browsing can restrict local storage.
}
applyTheme()
theme.addEventListener('change', () => {
  applyTheme()
  try {
    localStorage.setItem(preference, theme.value)
  } catch {
    // The selection still applies to this page.
  }
})

const menu = document.querySelector('.menu')
const nav = document.querySelector('#nav')
menu.addEventListener('click', () => {
  menu.setAttribute('aria-expanded', menu.getAttribute('aria-expanded') !== 'true')
})

document.addEventListener('click', event => {
  if (!menu.contains(event.target)) menu.setAttribute('aria-expanded', 'false')
})

document.addEventListener('keydown', event => {
  if (event.key === 'Escape' && menu.getAttribute('aria-expanded') === 'true') {
    menu.setAttribute('aria-expanded', 'false')
    menu.focus()
  }
})

document.addEventListener('focusin', event => {
  if (event.target !== menu && !nav.contains(event.target)) {
    menu.setAttribute('aria-expanded', 'false')
  }
})

const choices = document.querySelectorAll('.choices button')
for (const choice of choices) {
  choice.addEventListener('click', () => {
    for (const current of choices) {
      current.setAttribute('aria-pressed', current === choice)
      document.getElementById(current.getAttribute('aria-controls')).hidden = current !== choice
    }
  })
}

const command = document.querySelector('.command code')
const statusMessage = document.querySelector('.command span')
let clearMessage

document.querySelector('.command button').addEventListener('click', async () => {
  clearTimeout(clearMessage)
  try {
    await navigator.clipboard.writeText(command.textContent)
    statusMessage.textContent = '已复制克隆命令'
  } catch {
    const selection = window.getSelection()
    selection.selectAllChildren(command)
    statusMessage.textContent = '已选中命令，请手动复制'
  }
  clearMessage = setTimeout(() => { statusMessage.textContent = '' }, 3000)
})

// Vary the control points of the same two curves to form a continuous ink wash.
const tide = document.querySelector('.tide')
for (let index = 0; index < 38; index++) {
  const t = index / 37
  const line = document.createElementNS('http://www.w3.org/2000/svg', 'path')
  const left = 'M-20 ' + (65 + 210 * t)
  const rise = ' C260 ' + (330 - 260 * t) + ' 480 ' + (128 + 168 * t) + ' 760 ' + (202 + 55 * t)
  const curl = ' S1190 ' + (322 - 218 * t) + ' 1460 ' + (25 + 195 * t)
  line.setAttribute('d', left + rise + curl)
  line.setAttribute('opacity', .08 + .22 * Math.sin(Math.PI * t))
  tide.append(line)
}
