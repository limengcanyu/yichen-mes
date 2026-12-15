import request from './request'

export function login(username: string, password: string) {
  return request.post('/v1/auth/login', { username, password })
}

export function getMe() {
  return request.get('/v1/auth/me')
}
