podTemplate(yaml: '''
spec:
  containers:
  - name: shell
    image: ubuntu
    command:
    - sleep
    args:
    - infinity
''') {
  node(POD_LABEL) {
    withEnv(['DUMMY=this.is_$MY_String']) {
      sh 'echo "outside container: $DUMMY"'
      container('shell') {
        sh 'echo "inside container: $DUMMY"'
      }
    }
  }
}
