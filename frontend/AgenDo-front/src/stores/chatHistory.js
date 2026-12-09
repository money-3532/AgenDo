let database

function openDatabase() {
  database ??= new Promise((resolve, reject) => {
    const opening = indexedDB.open('agendo-chat', 1)
    opening.onupgradeneeded = () => opening.result.createObjectStore('accounts')
    opening.onsuccess = () => resolve(opening.result)
    opening.onerror = () => reject(opening.error)
  })
  return database
}

export async function readChat(account) {
  const db = await openDatabase()
  return new Promise((resolve, reject) => {
    const read = db.transaction('accounts').objectStore('accounts').get(account)
    read.onsuccess = () => resolve(read.result)
    read.onerror = () => reject(read.error)
  })
}

export async function writeChat(account, history) {
  const db = await openDatabase()
  return new Promise((resolve, reject) => {
    const transaction = db.transaction('accounts', 'readwrite')
    transaction.objectStore('accounts').put(history, account)
    transaction.oncomplete = () => resolve()
    transaction.onabort = () => reject(transaction.error)
  })
}
