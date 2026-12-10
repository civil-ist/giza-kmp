require 'xcodeproj'

project_path = File.expand_path('iosApp/iosApp.xcodeproj', Dir.pwd)
project = Xcodeproj::Project.open(project_path)

app_target = project.targets.find { |t| t.name == 'iosApp' } or abort('iosApp target not found')

test_target = project.targets.find { |t| t.name == 'iosAppUITests' }
unless test_target
  test_target = project.new_target(:ui_test_bundle, 'iosAppUITests', :ios, '18.0')
  test_target.add_dependency(app_target)
end

group = project.main_group.find_subpath('iosAppUITests', true)
group.path = 'iosAppUITests'
group.source_tree = '<group>'
file_ref = group.files.find { |f| f.path == 'iosAppUITests.swift' } || group.new_file('iosAppUITests.swift')
test_target.source_build_phase.add_file_reference(file_ref) unless test_target.source_build_phase.files_references.include?(file_ref)

app_bundle_id = app_target.build_configurations.first.build_settings['PRODUCT_BUNDLE_IDENTIFIER'] || 'ist.civil.giza.dev'
test_target.build_configurations.each do |config|
  # The project xcconfig sets PRODUCT_NAME=Giza, which the test target would inherit and
  # collide with the app's Swift module. Name it for itself.
  config.build_settings['PRODUCT_NAME'] = 'iosAppUITests'
  config.build_settings['PRODUCT_MODULE_NAME'] = 'iosAppUITests'
  config.build_settings['TEST_TARGET_NAME'] = 'iosApp'
  config.build_settings['PRODUCT_BUNDLE_IDENTIFIER'] = "#{app_bundle_id}.uitests"
  config.build_settings['DEVELOPMENT_TEAM'] = 'D645592R22'
  config.build_settings['CODE_SIGN_STYLE'] = 'Automatic'
  config.build_settings['SWIFT_VERSION'] = '5.0'
  config.build_settings['IPHONEOS_DEPLOYMENT_TARGET'] = '18.0'
  config.build_settings['GENERATE_INFOPLIST_FILE'] = 'YES'
end

project.save

# A shared scheme so `xcodebuild test -scheme iosAppUITests` works.
scheme_path = File.join(project_path, 'xcshareddata', 'xcschemes', 'iosAppUITests.xcscheme')
unless File.exist?(scheme_path)
  scheme = Xcodeproj::XCScheme.new
  scheme.add_build_target(app_target)
  scheme.add_test_target(test_target)
  scheme.set_launch_target(app_target)
  scheme.save_as(project_path, 'iosAppUITests', true)
end
puts "iosAppUITests ready (app bundle #{app_bundle_id})"
