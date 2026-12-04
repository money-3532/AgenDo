import { request } from './http'

export const accountCapabilities = () => request('/account-capabilities')
export const accountBindings = () => request('/account/contact-bindings')

export function requestVerification(purpose, contact) {
  return request('/account-verifications', {
    method: 'POST', body: { purpose, ...contact }, login: purpose !== 'BIND',
  })
}

export function submitVerification(purpose, body) {
  const paths = { REGISTER: '/accounts', RESET: '/password-resets', BIND: '/account/contact-bindings' }
  return request(paths[purpose], { method: 'POST', body, login: purpose !== 'BIND' })
}
