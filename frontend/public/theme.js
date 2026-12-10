// 保存した表示の色（ライト・ダーク）を、画面を描く前に当てる（CSP で埋め込みのスクリプトを禁じているので別のファイルにする）
try { var t = localStorage.getItem('skorimako.theme'); if (t === 'light' || t === 'dark') document.documentElement.setAttribute('data-theme', t) } catch (e) {}
