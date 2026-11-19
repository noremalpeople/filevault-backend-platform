export function syntheticPdf(sentence) {
  if (!/^[A-Za-z0-9 ./:-]+$/.test(sentence)) throw new Error('Simple fixture text required')
  const content = 'BT /F1 14 Tf 40 760 Td (' + sentence + ') Tj ET\n'
  const objects = [
    '<</Type/Catalog/Pages 2 0 R>>',
    '<</Type/Pages/Count 1/Kids[3 0 R]>>',
    '<</Type/Page/MediaBox[0 0 595 842]/Parent 2 0 R/Resources<</Font<</F1 4 0 R>>>>/Contents 5 0 R>>',
    '<</Type/Font/Subtype/Type1/BaseFont/Helvetica>>',
    '<</Length ' + Buffer.byteLength(content) + '>>\nstream\n' + content + 'endstream',
  ]
  let output = '%PDF-1.4\n'
  const offsets = ['0000000000 65535 f \n']
  for (const [i, object] of objects.entries()) {
    offsets.push(String(Buffer.byteLength(output)).padStart(10, '0') + ' 00000 n \n')
    output += (i + 1) + ' 0 obj\n' + object + '\nendobj\n'
  }
  const xref = Buffer.byteLength(output)
  output += 'xref\n0 6\n' + offsets.join('') + 'trailer\n<</Size 6/Root 1 0 R>>\nstartxref\n' + xref + '\n%%EOF\n'
  return Buffer.from(output)
}
